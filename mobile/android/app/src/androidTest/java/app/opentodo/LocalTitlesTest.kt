package app.opentodo

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [LocalTitles] in the app's web view. The page stands in for a web app that hands an encrypted
 * account's reminders over without a title, with its database as the web app stores it.
 */
@RunWith(AndroidJUnit4::class)
class LocalTitlesTest {
    @get:Rule val notifications: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS) else GrantPermissionRule.grant()

    private lateinit var server: FakeServer

    @Before fun setUp() {
        resetApp()
        allowExactAlarms()
        server = FakeServer()
        Prefs(context).server = server.origin
        Prefs(context).nativeScreens = false
    }

    @After fun tearDown() {
        server.shutdown()
        resetApp()
    }

    /** The app on a page whose database holds one task, due at 14:00 on the day of [fireAt], and [meta] next to the encryption's own rows. */
    private fun open(fireAt: Long, meta: String = ""): WebView {
        lateinit var web: WebView
        ActivityScenario.launch(MainActivity::class.java).onActivity { web = it.findViewById(R.id.web) }
        server.waitForPath("/")
        web.waitForJs("location.origin + location.pathname", "\"${server.origin}/\"")
        web.waitForJs("document.readyState", "\"complete\"")
        web.js(
            """(function () {
              var d = new Date($fireAt), pad = function (n) { return ('0' + n).slice(-2) }, r = indexedDB.open('opentodo', 1);
              r.onupgradeneeded = function () {
                r.result.createObjectStore('meta', { keyPath: 'key' });
                r.result.createObjectStore('userPrefs', { keyPath: 'id' });
                r.result.createObjectStore('tasks', { keyPath: 'id' });
              };
              r.onsuccess = function () {
                var tx = r.result.transaction(['meta', 'tasks'], 'readwrite');
                [{ key: 'e2ee.enabled', value: true }, { key: 'e2ee.key', value: 'a key' }$meta].forEach(function (row) { tx.objectStore('meta').put(row) });
                tx.objectStore('tasks').put({ id: 'task-1', title: 'Call the plumber', due: { date: d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()), time: '14:00' } });
                tx.oncomplete = function () { r.result.close(); window.stored = true };
              };
            })()""".trimIndent(),
        )
        web.waitForJs("window.stored === true", "true")
        return web
    }

    /** Hands the schedules over one right after the other, as the web app does, and waits for every answer. */
    private fun handOver(web: WebView, vararg schedules: String) {
        web.js("window.answers = 0;" + schedules.joinToString("") { "opentodoShell.scheduleReminders(${JSONObject.quote(it)}).then(function () { window.answers++ });" })
        web.waitForJs("window.answers", schedules.size.toString())
    }

    private fun untitled(fireAt: Long) = """[{"id":"r1","taskId":"task-1","fireAt":$fireAt}]"""

    private fun stored() = ReminderSchedule.parse(Prefs(context).reminders, null)

    @Test fun aReminderOfAnEncryptedAccountNamesItsTask() {
        val fireAt = System.currentTimeMillis() + 4_000
        handOver(open(fireAt), untitled(fireAt))
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = Notifier.notificationId("r1")
        waitUntil("the reminder's notification", 30_000) { manager.activeNotifications.any { it.id == id } }
        val extras = manager.activeNotifications.first { it.id == id }.notification.extras
        assertEquals("Call the plumber", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Today 14:00", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test fun aScheduleClearedWhileTheTitlesAreReadStaysClear() {
        val fireAt = System.currentTimeMillis() + 60 * 60_000
        val web = open(fireAt)
        handOver(web, untitled(fireAt), "[]")
        assertEquals(emptyList<ShellReminder>(), stored())
        handOver(web, untitled(fireAt), "[]", untitled(fireAt))
        assertEquals(listOf("Call the plumber"), stored().map { it.title })
    }

    @Test fun includeTaskTitlesTurnsItOff() {
        val fireAt = System.currentTimeMillis() + 60 * 60_000
        handOver(open(fireAt, ", { key: 'push:includeContent', value: false }"), untitled(fireAt))
        assertEquals(1, stored().size)
        assertNull(stored()[0].title)
        assertNull(stored()[0].due)
    }
}
