package app.pocketmind

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import app.pocketmind.chat.MainViewModel
import app.pocketmind.ui.PocketMindRoot

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (dark) darkColorScheme(primary = Color(0xFF9FB4FF), primaryContainer = Color(0xFF2E3A59))
            else lightColorScheme(primary = Color(0xFF2E3A59), primaryContainer = Color(0xFFDCE3FF))
            MaterialTheme(colorScheme = scheme) {
                Surface { PocketMindRoot(vm) }
            }
        }
    }
}
