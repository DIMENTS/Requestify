package nl.diments.requestify.ui.common

import androidx.compose.runtime.staticCompositionLocalOf
import com.jetbrains.AccessibleAnnouncer
import com.jetbrains.JBR
import java.awt.KeyboardFocusManager
import javax.accessibility.Accessible

/**
 * Lets a screen reader say something that shows up away from the focus, once it is done talking. Compose's live regions
 * reach no screen reader on the desktop, so this is the JetBrains Runtime's announcer; on another JDK nothing is said.
 */
val LocalAnnouncer = staticCompositionLocalOf<(String) -> Unit> { ::announce }

private fun announce(text: String) {
    runCatching {
        if (!JBR.isAccessibleAnnouncerSupported()) return
        val window = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow as? Accessible ?: return
        JBR.getAccessibleAnnouncer().announce(window, text, AccessibleAnnouncer.ANNOUNCE_WITHOUT_INTERRUPTING_CURRENT_OUTPUT)
    }
}
