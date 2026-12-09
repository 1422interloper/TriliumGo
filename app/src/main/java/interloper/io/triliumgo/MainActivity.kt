package interloper.io.triliumgo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dagger.hilt.android.AndroidEntryPoint
import interloper.io.triliumgo.ui.AppRoot
import interloper.io.triliumgo.ui.theme.TriliumGoTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TriliumGoTheme {
                AppRoot()
            }
        }
    }
}
