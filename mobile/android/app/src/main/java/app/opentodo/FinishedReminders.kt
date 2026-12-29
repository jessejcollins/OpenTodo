package app.opentodo

/**
 * Closes the notifications of tasks finished on another device, whatever the server's version, and the
 * titled ones of an account that was locked, which the app does not do itself.
 *
 * With every schedule the web app hands over, the page script ([Bridge.script]) asks which reminders
 * are showing, looks their tasks up in the web app's own database on this phone, and withdraws those of
 * a finished task or of an occurrence the reminder has moved on from. While a reminder is showing, the
 * app itself syncs every 15 minutes ([Scheduler.checkShown]), also while the phone sleeps.
 */
object FinishedReminders {
    /**
     * Defines `closeFinished(done)`: withdraws what is out of date, then calls `done`, always and within
     * three seconds. Plain JavaScript inside the page script's function; it only reads the database.
     */
    const val SCRIPT = """
              function closeFinished(done) {
                var ended = false, end = function () { if (!ended) { ended = true; done() } };
                setTimeout(end, 3000);
                call('shownReminders', []).then(function (shown) {
                  return shown && shown.length ? readShown(shown) : [];
                }).then(function (gone) {
                  if (gone.length) send('withdrawReminders', [JSON.stringify(gone.map(function (s) { return { id: s.id, before: s.at } }))]);
                }).catch(function () {}).then(end);
              }

              // Which of the showing reminders are out of date.
              function readShown(shown) {
                return new Promise(function (resolve, reject) {
                  var r = indexedDB.open('opentodo');
                  r.onupgradeneeded = function () { r.transaction.abort() };
                  r.onerror = function () { reject(r.error) };
                  r.onsuccess = function () {
                    var db = r.result;
                    try {
                      var tx = db.transaction(['meta', 'reminders', 'tasks']);
                      var get = function (store, key) { return tx.objectStore(store).get(key) };
                      var encrypted = get('meta', 'e2ee.enabled'), key = get('meta', 'e2ee.key');
                      var rows = shown.map(function (s) { return { reminder: get('reminders', s.id), task: get('tasks', s.taskId) } });
                      tx.oncomplete = function () {
                        var value = function (row) { return row.result && row.result.value };
                        // Locked: the decrypted titles leave the phone's screen with everything else.
                        var locked = value(encrypted) === true && !value(key);
                        resolve(shown.filter(function (s, i) {
                          var reminder = rows[i].reminder.result, task = rows[i].task.result;
                          if (locked && s.named) return true;
                          if (task && task.completed_at) return true;
                          // The next occurrence, a later due or a snooze: this firing is over. A firing that only
                          // repeats is later than the stored one and stays.
                          return !!(reminder && reminder.fire_at > s.at + 60000);
                        }));
                      };
                      tx.onabort = function () { reject(tx.error) };
                    } catch (x) { reject(x) }
                    db.close();
                  };
                });
              }
    """
}
