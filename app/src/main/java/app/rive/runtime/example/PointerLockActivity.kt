package app.rive.runtime.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import app.rive.RiveLog
import app.rive.runtime.kotlin.RiveAnimationView
import app.rive.runtime.kotlin.core.Fit

/**
 * Two knobs to drag with a mouse. The blue one is an ordinary drag. The orange one locks the
 * pointer: the cursor hides and the knob follows the mouse however far it travels, until the
 * button lifts or Escape is pressed.
 */
class PointerLockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RiveLog.logger = RiveLog.LogcatLogger()
        setContentView(
            RiveAnimationView(this).apply {
                setRiveResource(R.raw.pointer_lock_drag, stateMachineName = "SM", fit = Fit.CONTAIN)
            }
        )
    }
}
