package com.assistant

import android.content.Intent
import android.provider.Settings
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pins where the role button sends the user, because the answer is not obvious
 * and the wrong one is invisible until someone taps it.
 *
 * ## What this is guarding
 *
 * The button used to launch `RoleManager.createRequestRoleIntent(ROLE_ASSISTANT)`.
 * That is a trap: `isRoleAvailable(ROLE_ASSISTANT)` returns true, so the button
 * enables and looks correct, but the resulting dialog immediately fails with
 *
 * ```
 * E RequestRoleActivity: Role is not requestable: android.app.role.ASSISTANT
 * ```
 *
 * `ROLE_ASSISTANT` is not a *requestable* role — it is only changeable by the
 * user from the digital-assistant picker, so `ACTION_VOICE_INPUT_SETTINGS` is
 * the route that works. On the phone this was never seen because the role had
 * been granted from the shell, so the `isRoleHeld` branch always ran and the
 * button never appeared.
 *
 * The whole point of the test is the started *action*. A plain JVM test cannot
 * catch this regression: `Settings.ACTION_VOICE_INPUT_SETTINGS` is a compile-time
 * string constant, so a test that merely asserts the constant still passes after
 * someone replaces the intent with the role request, whose action is
 * `android.intent.action.REQUEST_ROLE`. Robolectric records what was actually
 * launched, so the intent has to be inspected, not described.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityTest {

    @Test
    fun `role button opens the digital assistant picker`() {
        val activity = launched()

        // Called directly rather than through the Compose tree: what is under
        // test is which intent leaves the activity, and driving a semantic node
        // finder under Robolectric would add flake without adding coverage.
        activity.requestAssistantRole()

        val started = shadowOf(activity).nextStartedActivity
        assertThat(started.action)
            .isEqualTo(Settings.ACTION_VOICE_INPUT_SETTINGS)
        assertThat(started.action).isNotEqualTo("android.intent.action.REQUEST_ROLE")
    }

    @Test
    fun `picker intent can start from a non-activity context`() {
        val activity = launched()

        activity.requestAssistantRole()

        // FLAG_ACTIVITY_NEW_TASK is what makes the same intent usable when the
        // call has no Activity context to fall back on; Settings is reached both
        // ways, and dropping the flag only breaks the path that is not tested at
        // runtime here.
        val flags = shadowOf(activity).nextStartedActivity.flags
        assertThat(flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            .isEqualTo(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** An activity that has run `onCreate`, which is where `setContent` and the first role read happen. */
    private fun launched(): MainActivity {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        controller.setup()
        return controller.get()
    }
}
