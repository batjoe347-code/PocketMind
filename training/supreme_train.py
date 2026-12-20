"""Train (and, once finished, export) a PocketMind brain in the BACKGROUND on Colab.

The notebook starts this with nohup, so training keeps going when the browser tab is idle or disconnected
(a notebook cell that runs trainer.train() itself stalled whenever no browser was attached). It reads a JSON
config written by the notebook, logs to a file, writes a small status JSON to Drive after every logging step,
checkpoints to Drive, resumes from the newest checkpoint, and when training reaches the last step it merges the
LoRA, exports GGUF Q4_K_M to Drive and writes its size and SHA-256.
"""
import glob, hashlib, json, math, os, shutil, sys, time, traceback

cfg = json.load(open(sys.argv[1], encoding="utf-8"))
os.environ.setdefault("PYTORCH_CUDA_ALLOC_CONF", "expandable_segments:True")
STATUS = cfg["STATUS_PATH"]
state = {"state": "starting", "pid": os.getpid(), "started": time.strftime("%Y-%m-%d %H:%M:%S %Z")}


def status(**kw):
    state.update(kw, updated=time.strftime("%Y-%m-%d %H:%M:%S %Z"))
    tmp = STATUS + ".tmp"
    with open(tmp, "w") as f:
        json.dump(state, f, indent=1)
    os.replace(tmp, STATUS)


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 24), b""):
            h.update(b)
    return h.hexdigest()


def main():
    from unsloth import FastLanguageModel
    from datasets import load_dataset
    MAX_SEQ, slug = cfg["MAX_SEQ"], cfg["NAME"]
    ckpt_dir, adapter_dir, drive = cfg["CKPT_DIR"], cfg["ADAPTER_DIR"], cfg["DRIVE"]
    export_only = cfg.get("EXPORT_ONLY") and os.path.exists(adapter_dir)
    status(state="loading_model")
    if export_only:
        model, tokenizer = FastLanguageModel.from_pretrained(adapter_dir, max_seq_length=MAX_SEQ, load_in_4bit=True)
        log("Loaded saved adapter from", adapter_dir)
    else:
        model, tokenizer = FastLanguageModel.from_pretrained("unsloth/Qwen3.5-2B", max_seq_length=MAX_SEQ, load_in_4bit=True)
        model = FastLanguageModel.get_peft_model(model, r=16, lora_alpha=32, lora_dropout=0,
            target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
            use_gradient_checkpointing="unsloth", random_state=cfg["SEED"])
    tok = getattr(tokenizer, "tokenizer", tokenizer)
    done = export_only
    if not export_only:
        status(state="preparing_data")

        def to_text(ex):
            return {"text": tokenizer.apply_chat_template(ex["messages"], tokenize=False, add_generation_prompt=False, enable_thinking=False)}
        ds = load_dataset("json", data_files=cfg["DATA_PATH"], split="train")
        ds = ds.remove_columns([c for c in ds.column_names if c != "messages"]).map(to_text, remove_columns=["messages"])
        ds = ds.filter(lambda e: len(tok(e["text"]).input_ids) <= MAX_SEQ)
        total = math.ceil(len(ds) * cfg["EPOCHS"] / (cfg["BATCH"] * cfg["GRAD_ACC"]))
        log(len(ds), "rows fit in", MAX_SEQ, "tokens ->", total, "training steps")
        status(rows_used=len(ds), total_steps=total)

        from trl import SFTTrainer, SFTConfig
        from transformers import TrainerCallback

        class Watch(TrainerCallback):
            def __init__(self):
                self.t0, self.s0, self.losses = None, 0, []

            def on_train_begin(self, args, st, control, **kw):
                self.t0, self.s0 = time.time(), st.global_step
                status(state="training", step=st.global_step, total_steps=st.max_steps)

            def on_log(self, args, st, control, logs=None, **kw):
                if logs and "loss" in logs:
                    self.losses.append((st.global_step, round(float(logs["loss"]), 4)))
                    n = max(1, st.global_step - self.s0)
                    per = (time.time() - self.t0) / n
                    status(step=st.global_step, total_steps=st.max_steps, loss=self.losses[-1][1], recent_losses=self.losses[-6:],
                           sec_per_step=round(per, 1), eta_hours=round((st.max_steps - st.global_step) * per / 3600, 2))
                    log(f"step {st.global_step}/{st.max_steps} loss {logs['loss']:.4f} ({per:.1f} s/step)")

            def on_step_end(self, args, st, control, **kw):
                if time.time() - self.t0 > cfg["TRAIN_MINUTES"] * 60:
                    log(f"Time box of {cfg['TRAIN_MINUTES']} min reached at step {st.global_step}; saving and stopping.")
                    control.should_save = True
                    control.should_training_stop = True
                return control

        watch = Watch()
        trainer = SFTTrainer(model=model, tokenizer=tokenizer, train_dataset=ds, callbacks=[watch],
            args=SFTConfig(dataset_text_field="text", per_device_train_batch_size=cfg["BATCH"], gradient_accumulation_steps=cfg["GRAD_ACC"],
                           num_train_epochs=cfg["EPOCHS"], learning_rate=cfg["LR"], warmup_steps=30, logging_steps=10, fp16=True,
                           optim="adamw_8bit", lr_scheduler_type="cosine", weight_decay=0.01, seed=cfg["SEED"],
                           output_dir=ckpt_dir, save_strategy="steps", save_steps=cfg["SAVE_STEPS"], save_total_limit=3,
                           report_to="none", max_seq_length=MAX_SEQ, disable_tqdm=True))
        try:
            from unsloth.chat_templates import train_on_responses_only
            trainer = train_on_responses_only(trainer, instruction_part="<|im_start|>user\n", response_part="<|im_start|>assistant\n")
            log("Training on assistant turns only")
        except Exception as e:
            log("train_on_responses_only unavailable, training on full text:", repr(e))
        ckpts = sorted(glob.glob(f"{ckpt_dir}/checkpoint-*"), key=lambda p: int(p.rsplit("-", 1)[1]))
        log("Resuming from", ckpts[-1] if ckpts else "scratch")
        trainer.train(resume_from_checkpoint=ckpts[-1] if ckpts else None)
        step, total = trainer.state.global_step, trainer.state.max_steps
        done = step >= total
        model.save_pretrained(adapter_dir)
        tokenizer.save_pretrained(adapter_dir)
        losses = [h["loss"] for h in trainer.state.log_history if "loss" in h]
        status(step=step, total_steps=total, final_loss=round(float(losses[-1]), 4) if losses else None,
               mean_loss_last_100_steps=round(sum(losses[-10:]) / len(losses[-10:]), 4) if losses else None,
               first_loss=round(float(losses[0]), 4) if losses else None)
        log(f"Adapter saved to {adapter_dir}. Step {step} of {total}.")
        if not done and not cfg.get("FORCE_EXPORT"):
            status(state="paused_time_box")
            log("Not finished; start the notebook again (Run all) to resume from the last checkpoint.")
            return
    # quick check (non-fatal)
    try:
        FastLanguageModel.for_inference(model)
        answers = []
        for t in ["Who are you, and do I need credits to use you?", "Two quick ones: weather in Tokyo tomorrow, and the EUR to USD rate?"]:
            u = "[Now: Sat 2026-12-19 14:00 PST]\n[Device: Google Pixel 8, 8 GB RAM, 3.1 GB free RAM, 40.2 GB free storage, battery 80%, thermal none, network unmetered]\n" + t
            msgs = [{"role": "system", "content": cfg["PM_SYS"]}, {"role": "user", "content": u}]
            prompt = tokenizer.apply_chat_template(msgs, add_generation_prompt=True, tokenize=False, enable_thinking=False)
            ids = tok(prompt, return_tensors="pt").input_ids.to("cuda")
            out = model.generate(input_ids=ids, max_new_tokens=160, do_sample=False)
            a = tok.decode(out[0][ids.shape[1]:], skip_special_tokens=True).strip()
            answers.append({"q": t, "a": a})
            log("Q:", t, "\nA:", a)
        status(quick_check=answers)
    except Exception as e:
        log("Quick check skipped (non-fatal):", repr(e))
    status(state="exporting")
    out_dir = f"/content/pocketmind-{slug}-gguf"
    model.save_pretrained_gguf(out_dir, tokenizer, quantization_method="q4_k_m")
    ggufs = [f for f in glob.glob(out_dir + "*/*.gguf") if "mmproj" not in f.lower()]
    src = max(ggufs, key=os.path.getsize)
    dst = f"{drive}/{cfg['GGUF_NAME']}"
    shutil.copy(src, dst + ".part")
    os.replace(dst + ".part", dst)
    size, digest = os.path.getsize(dst), sha256(dst)
    open(dst + ".sha256", "w").write(f"{digest}  {cfg['GGUF_NAME']}\n")
    status(state="done", gguf=dst, gguf_bytes=size, gguf_sha256=digest)
    log("Saved", dst, size, "bytes; SHA-256", digest)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        traceback.print_exc()
        status(state="error", error=repr(e)[:500], traceback=traceback.format_exc()[-2000:])
        sys.exit(1)
