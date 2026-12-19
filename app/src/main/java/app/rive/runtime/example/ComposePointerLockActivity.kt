package app.rive.runtime.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.rive.Result
import app.rive.Rive
import app.rive.RiveFileSource
import app.rive.RiveLog
import app.rive.rememberRiveFile
import app.rive.rememberRiveWorker

/**
 * Two knobs to drag with a mouse. The blue one is an ordinary drag. The orange one locks the
 * pointer: the cursor hides and the knob follows the mouse however far it travels, until the
 * button lifts or Escape is pressed.
 */
class ComposePointerLockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RiveLog.logger = RiveLog.LogcatLogger()

        setContent {
            val riveWorker = rememberRiveWorker()
            val riveFile = rememberRiveFile(
                RiveFileSource.RawRes.from(R.raw.pointer_lock_drag),
                riveWorker
            )
            when (riveFile) {
                is Result.Loading -> LoadingIndicator()
                is Result.Error -> ErrorMessage(riveFile.throwable)
                is Result.Success -> Rive(riveFile.value, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
