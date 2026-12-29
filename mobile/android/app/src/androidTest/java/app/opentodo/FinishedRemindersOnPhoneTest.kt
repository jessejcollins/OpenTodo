package app.opentodo

import android.Manifest
import android.os.Build
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [FinishedReminders] in the app's web view. The page stands in for a web app that hands over its
 * schedule and no withdrawal, with its database as the web app stores it.
 */
@RunWith(AndroidJUnit4::class)
class FinishedRemindersOnPhoneTest {
    @get:Rule val notifications: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS) else GrantPermissionRule.grant()

    private lateinit var server: FakeServer
    private val at = System.currentTimeMillis() - 5 * 60_000

    @Before fun setUp() {
        resetApp()
        server = FakeServer()
        Prefs(context).server = server.origin
        Prefs(context).nativeScreens = false
    }

    @After fun tearDown() {
        server.shutdown()
        resetApp()
    }

    private fun show(vararg ids: String, title: String? = "Call the plumber") {
        for (id in ids) Notifier.reminder(context, ShellReminder(id, "task-$id", at, title))
        waitUntil("the notifications") { showing() == ids.toSet() }
    }

    private fun showing() = Notifier.showing(context).map { it.reminderId }.toSet()

    /** The app on a page whose database holds [rows] (store to row, as JavaScript), then one hand-over of an empty schedule. */
    private fun handOver(vararg rows: Pair<String, String>) {
        lateinit var web: WebView
        ActivityScenario.launch(MainActivity::class.java).onActivity { web = it.findViewById(R.id.web) }
        server.waitForPath("/")
        web.waitForJs("location.origin + location.pathname", "\"${server.origin}/\"")
        web.waitForJs("document.readyState", "\"complete\"")
        web.js(
            """(function () {
              var r = indexedDB.open('opentodo', 1);
              r.onupgradeneeded = function () {
                r.result.createObjectStore('meta', { keyPath: 'key' });
                ['userPrefs', 'tasks', 'reminders'].forEach(function (s) { r.result.createObjectStore(s, { keyPath: 'id' }) });
              };
              r.onsuccess = function () {
                var tx = r.result.transaction(['meta', 'tasks', 'reminders'], 'readwrite');
                ${rows.joinToString("") { (store, row) -> "tx.objectStore('$store').put($row);" }}
                tx.oncomplete = function () { r.result.close(); window.stored = true };
              };
            })()""".trimIndent(),
        )
        web.waitForJs("window.stored === true", "true")
        web.js("opentodoShell.scheduleReminders('[]').then(function () { window.handed = true })")
        web.waitForJs("window.handed === true", "true")
    }

    @Test fun closesATaskFinishedBeforeItsReminderFiredAndKeepsTheRest() {
        show("early", "late", "open", "repeats", "moved", "unknown")
        handOver(
            "tasks" to "{ id: 'task-early', completed_at: ${at - 60_000} }", "reminders" to "{ id: 'early', fire_at: $at }",
            "tasks" to "{ id: 'task-late', completed_at: ${at + 60_000} }", "reminders" to "{ id: 'late', fire_at: $at }",
            "tasks" to "{ id: 'task-open' }", "reminders" to "{ id: 'open', fire_at: $at }",
            // Fires again every hour while its task is open: the stored time is the first firing.
            "tasks" to "{ id: 'task-repeats' }", "reminders" to "{ id: 'repeats', fire_at: ${at - 60 * 60_000}, repeat_minutes: 60 }",
            // A repeating task completed elsewhere: its reminder stands on the next occurrence.
            "tasks" to "{ id: 'task-moved' }", "reminders" to "{ id: 'moved', fire_at: ${at + 24 * 60 * 60_000} }",
        )
        waitUntil("the finished ones to close", 10_000) { showing() == setOf("open", "repeats", "unknown") }
        Thread.sleep(1_000)
        assertEquals(setOf("open", "repeats", "unknown"), showing())
    }

    @Test fun aLockedAccountTakesItsTitlesOffTheScreen() {
        show("named")
        Notifier.reminder(context, ShellReminder("generic", "task-generic", at, null))
        waitUntil("both") { showing() == setOf("named", "generic") }
        handOver("meta" to "{ key: 'e2ee.enabled', value: true }")
        waitUntil("the named one to close", 10_000) { showing() == setOf("generic") }
    }
}
