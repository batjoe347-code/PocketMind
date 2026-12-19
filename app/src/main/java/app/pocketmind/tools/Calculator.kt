package app.pocketmind.tools

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.*

/**
 * Exact-math tool: a small, safe expression evaluator (no code execution). Uses BigDecimal with
 * 34 significant digits for + - * / % and integer powers, doubles for functions.
 * Supports: numbers (1_000, 1e3), ( ), + - * / % ^ (or **), unary minus, factorial n!,
 * constants pi, e, and functions sqrt cbrt abs ln log log2 log10 exp sin cos tan asin acos atan
 * sinh cosh tanh floor ceil round min max pow hypot deg rad.
 */
object Calculator {
    internal val MC = MathContext.DECIMAL128

    fun evaluate(expr: String): String {
        val p = Parser(expr.replace("**", "^").replace("×", "*").replace("÷", "/").replace("−", "-").replace(",", "").replace("_", ""))
        val v = p.parseExpression()
        p.skipWs()
        if (p.pos < p.s.length) throw IllegalArgumentException("unexpected '${p.s[p.pos]}' at position ${p.pos + 1}")
        return format(v)
    }

    private fun format(v: BigDecimal): String {
        val stripped = v.round(MC).stripTrailingZeros()
        return if (stripped.scale() <= 0 && stripped.precision() <= 34) stripped.toPlainString()
        else if (stripped.abs() >= BigDecimal("1e-6") && stripped.abs() < BigDecimal("1e21")) stripped.toPlainString()
        else stripped.toString()
    }

    private class Parser(val s: String) {
        var pos = 0
        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }
        fun peek(): Char? { skipWs(); return s.getOrNull(pos) }
        fun eat(c: Char): Boolean { if (peek() == c) { pos++; return true }; return false }

        fun parseExpression(): BigDecimal {
            var v = parseTerm()
            while (true) {
                v = when {
                    eat('+') -> v.add(parseTerm(), Calculator.MC)
                    eat('-') -> v.subtract(parseTerm(), Calculator.MC)
                    else -> return v
                }
            }
        }

        fun parseTerm(): BigDecimal {
            var v = parseUnary()
            while (true) {
                v = when {
                    eat('*') -> v.multiply(parseUnary(), Calculator.MC)
                    eat('/') -> { val d = parseUnary(); if (d.signum() == 0) throw ArithmeticException("division by zero"); v.divide(d, Calculator.MC) }
                    eat('%') -> { val d = parseUnary(); if (d.signum() == 0) throw ArithmeticException("modulo by zero"); v.remainder(d, Calculator.MC) }
                    else -> return v
                }
            }
        }

        fun parseUnary(): BigDecimal = when {
            eat('-') -> parseUnary().negate()
            eat('+') -> parseUnary()
            else -> parsePower()
        }

        fun parsePower(): BigDecimal {
            val base = parsePostfix()
            if (eat('^')) {
                val exp = parseUnary()   // right-associative
                return Calculator.pow(base, exp)
            }
            return base
        }

        fun parsePostfix(): BigDecimal {
            var v = parseAtom()
            while (peek() == '!' && s.getOrNull(pos + 1) != '=') { pos++; v = Calculator.factorial(v) }
            return v
        }

        fun parseAtom(): BigDecimal {
            val c = peek() ?: throw IllegalArgumentException("expression ended early")
            if (c == '(') { pos++; val v = parseExpression(); if (!eat(')')) throw IllegalArgumentException("missing )"); return v }
            if (c.isDigit() || c == '.') return number()
            if (c.isLetter()) {
                val start = pos
                while (pos < s.length && (s[pos].isLetterOrDigit())) pos++
                val name = s.substring(start, pos).lowercase()
                when (name) {
                    "pi" -> return BigDecimal("3.141592653589793238462643383279503")
                    "e" -> return BigDecimal("2.718281828459045235360287471352662")
                }
                if (!eat('(')) throw IllegalArgumentException("unknown name '$name'")
                val args = mutableListOf(parseExpression())
                while (eat(',')) args += parseExpression()
                if (!eat(')')) throw IllegalArgumentException("missing ) after $name(")
                return Calculator.func(name, args)
            }
            throw IllegalArgumentException("unexpected '$c'")
        }

        fun number(): BigDecimal {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E') && s.getOrNull(pos + 1)?.let { it.isDigit() || it == '-' || it == '+' } == true) {
                pos += 2
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            return BigDecimal(s.substring(start, pos))
        }
    }

    private fun d(v: BigDecimal) = v.toDouble()

    /** BigDecimal square root by Newton's method (BigDecimal.sqrt needs API 33). */
    private fun sqrtBig(a: BigDecimal): BigDecimal {
        if (a.signum() == 0) return BigDecimal.ZERO
        var x = BigDecimal(sqrt(a.toDouble()), MC)
        val two = BigDecimal(2)
        repeat(6) { x = x.add(a.divide(x, MC), MC).divide(two, MC) }
        return x
    }
    private fun bd(x: Double): BigDecimal {
        if (x.isNaN() || x.isInfinite()) throw ArithmeticException("result is not a finite number")
        return BigDecimal(x, MathContext(16))
    }

    internal fun pow(b: BigDecimal, e: BigDecimal): BigDecimal {
        val isInt = e.stripTrailingZeros().scale() <= 0
        return if (isInt && e.abs() <= BigDecimal(9999)) {
            val n = e.toInt()
            if (n >= 0) b.pow(n, MC) else BigDecimal.ONE.divide(b.pow(-n, MC), MC)
        } else bd(d(b).pow(d(e)))
    }

    internal fun factorial(v: BigDecimal): BigDecimal {
        val n = runCatching { v.intValueExact() }.getOrElse { throw ArithmeticException("factorial needs a whole number") }
        if (n < 0 || n > 3000) throw ArithmeticException("factorial out of range")
        var r = BigDecimal.ONE
        for (i in 2..n) r = r.multiply(BigDecimal(i))
        return r
    }

    internal fun func(name: String, a: List<BigDecimal>): BigDecimal {
        fun one(): Double { if (a.size != 1) throw IllegalArgumentException("$name takes 1 argument"); return d(a[0]) }
        return when (name) {
            "sqrt" -> if (a.size == 1 && a[0].signum() >= 0) sqrtBig(a[0]) else throw ArithmeticException("sqrt of a negative number")
            "cbrt" -> bd(cbrt(one()))
            "abs" -> a.single().abs()
            "ln" -> bd(ln(one()))
            "log", "log10" -> if (a.size == 2) bd(ln(d(a[0])) / ln(d(a[1]))) else bd(log10(one()))
            "log2" -> bd(log2(one()))
            "exp" -> bd(exp(one()))
            "sin" -> bd(sin(one()))
            "cos" -> bd(cos(one()))
            "tan" -> bd(tan(one()))
            "asin" -> bd(asin(one()))
            "acos" -> bd(acos(one()))
            "atan" -> bd(if (a.size == 2) atan2(d(a[0]), d(a[1])) else atan(one()))
            "sinh" -> bd(sinh(one()))
            "cosh" -> bd(cosh(one()))
            "tanh" -> bd(tanh(one()))
            "floor" -> a.single().setScale(0, RoundingMode.FLOOR)
            "ceil" -> a.single().setScale(0, RoundingMode.CEILING)
            "round" -> if (a.size == 2) a[0].setScale(a[1].toInt(), RoundingMode.HALF_UP) else a.single().setScale(0, RoundingMode.HALF_UP)
            "min" -> a.minOrNull() ?: throw IllegalArgumentException("min needs arguments")
            "max" -> a.maxOrNull() ?: throw IllegalArgumentException("max needs arguments")
            "pow" -> if (a.size == 2) pow(a[0], a[1]) else throw IllegalArgumentException("pow takes 2 arguments")
            "hypot" -> bd(hypot(d(a[0]), d(a[1])))
            "deg" -> bd(Math.toDegrees(one()))
            "rad" -> bd(Math.toRadians(one()))
            else -> throw IllegalArgumentException("unknown function '$name'")
        }
    }
}
