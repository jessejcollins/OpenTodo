package app.opentodo

/**
 * Task titles in the notifications of an encrypted account, for a server whose web app keeps them out
 * of what it hands to the phone. The web app's own database on this phone holds the tasks decrypted, so
 * the page script ([Bridge.script]) reads them there and adds what is missing before Android gets it: a
 * reminder's title and due, a location reminder's title and the Focus session's, worded as the web app
 * words them on an account without encryption. Nothing is sent anywhere.
 *
 * "Include task titles" (Settings > Notifications) turns it off. A locked account hands over no task, so
 * there is nothing to add. A web app that hands the titles over itself leaves nothing to do here.
 */
object LocalTitles {
    /**
     * Defines `titled(method, args, post)`: posts a bridge call's arguments, with the missing titles added.
     * Plain JavaScript inside the page script's function; it never creates or changes the database.
     */
    const val SCRIPT = """
              var TITLED = { scheduleReminders: 1, scheduleGeofences: 1, publishFocus: 1 };
              var count = 0, open = 0, queue = {}, posted = {}, closing = [];

              function titled(method, args, post) {
                // The hidden run ends here and the page with it, so what is still being read goes out first.
                if (method === 'backgroundDone' && (open || closing.length)) {
                  Promise.all(Object.keys(queue).map(function (m) { return queue[m] }).concat(closing)).then(function () { post(args) });
                  return;
                }
                if (method === 'scheduleReminders') {
                  var closed = new Promise(closeFinished);
                  closing.push(closed);
                  closed.then(function () { closing.splice(closing.indexOf(closed), 1) });
                }
                if (!TITLED[method]) return post(args);
                var n = ++count, data, bare = [];
                try {
                  data = JSON.parse(args[0]);
                  bare = (method === 'scheduleReminders' ? data : method === 'scheduleGeofences' ? data.regions : [data])
                    .filter(function (item) { return item.taskId && !item.title });
                } catch (x) { /* handed over as it is */ }
                // Nothing to add (signed out, locked, no reminder, titles already there): at once, in the same tick.
                if (!bare.length) { posted[method] = { n: n, args: args }; return post(args) }
                open++;
                queue[method] = (queue[method] || Promise.resolve()).then(function () { return addTitles(bare) }).then(function () {
                  open--;
                  // A hand-over that went out at once while this one was reading has replaced it, so it stays the last.
                  var newer = posted[method];
                  post(newer && newer.n > n ? newer.args : [JSON.stringify(data)]);
                }).catch(function () {});
              }

              // Never fails and never holds a hand-over back for long: without an answer it goes out as it is.
              function addTitles(items) {
                var late = new Promise(function (resolve) { setTimeout(resolve, 3000) });
                return Promise.race([readTasks(items), late]).then(function (found) {
                  if (!found) return;
                  items.forEach(function (item, i) {
                    var task = found.tasks[i];
                    if (!task || !readable(task.title)) return;
                    item.title = task.title;
                    if (!item.fireAt) return;
                    try { var due = dueWords(task, item.fireAt, found.prefs); if (due) item.due = due } catch (x) { /* the title alone */ }
                  });
                }).catch(function () {});
              }

              // Set, and not ciphertext: while a device is still decrypting, some rows are.
              function readable(text) { return typeof text === 'string' && text.trim() !== '' && !/^enc:v\d+:/.test(text) }

              // The items' tasks from the web app's database; null when the account is not encrypted, is locked (no key
              // on this phone), or titles are off.
              function readTasks(items) {
                return new Promise(function (resolve, reject) {
                  var r = indexedDB.open('opentodo');
                  r.onupgradeneeded = function () { r.transaction.abort() };
                  r.onerror = function () { reject(r.error) };
                  r.onsuccess = function () {
                    var db = r.result;
                    try {
                      var tx = db.transaction(['meta', 'userPrefs', 'tasks']);
                      var get = function (store, key) { return tx.objectStore(store).get(key) };
                      var encrypted = get('meta', 'e2ee.enabled'), key = get('meta', 'e2ee.key');
                      var include = get('meta', 'push:includeContent'), prefs = get('userPrefs', 'me');
                      var tasks = items.map(function (item) { return get('tasks', item.taskId) });
                      tx.oncomplete = function () {
                        var value = function (row) { return row.result && row.result.value };
                        var on = value(encrypted) === true && value(key) && value(include) !== false;
                        resolve(on ? { prefs: prefs.result || {}, tasks: tasks.map(function (t) { return t.result }) } : null);
                      };
                      tx.onabort = function () { reject(tx.error) };
                    } catch (x) { reject(x) }
                    db.close(); // Once the transaction is done; it never holds up the web app's own upgrade.
                  };
                });
              }

              // The web app's words (its locale files): today, tomorrow, and a habit's small step that still counts.
              var WORDS = {
                en: ['Today', 'Tomorrow', '{} is enough'], de: ['Heute', 'Morgen', '{} reicht'],
                fr: ['Aujourd’hui', 'Demain', '{} suffit'], es: ['Hoy', 'Mañana', 'Con {} basta'],
                it: ['Oggi', 'Domani', 'Basta {}'], pt: ['Hoje', 'Amanhã', '{} já basta'],
                zh: ['今天', '明天', '{}就够了'], nl: ['Vandaag', 'Morgen', '{} is genoeg'],
                tr: ['Bugün', 'Yarın', '{} yeterli'], pl: ['Dziś', 'Jutro', '{} wystarczy'],
                ru: ['Сегодня', 'Завтра', 'Достаточно: {}'], ja: ['今日', '明日', '{}で十分'],
                ar: ['اليوم', 'غدًا', '{} يكفي'], cs: ['Dnes', 'Zítra', '{} stačí'], sv: ['Idag', 'Imorgon', '{} räcker'],
                ca: ['Avui', 'Demà', 'N’hi ha prou amb {}'], da: ['I dag', 'I morgen', '{} er nok'], 'zh-TW': ['今天', '明天', '{} 就夠了']
              };

              function pad(n) { return (n < 10 ? '0' : '') + n }
              function isoDay(d) { return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) }
              function dayOf(iso, plus) { var p = iso.split('-').map(Number); return new Date(p[0], p[1] - 1, p[2] + (plus || 0)) }

              // The due as of the firing (web/src/lib/reminderBody.ts and dates.ts): "Today 14:00", "Friday", "3 Nov 09:30".
              function dueWords(task, fireAt, prefs) {
                var words = WORDS[document.documentElement.lang] || WORDS.en, at = new Date(fireAt), due = task.due;
                if (task.habit && readable(task.habit_tiny)) {
                  var tiny = task.habit_tiny.trim();
                  return words[2].split('{}').join(tiny.charAt(0).toUpperCase() + tiny.slice(1));
                }
                if (!due || !due.date) return null;
                var date = due.date, time = due.time, local = null;
                // A habit reminds at several times of the day: each names its own. A due in another zone, on this phone's clock.
                if (time && task.habit) local = at;
                else if (time && due.tz) try { local = zoned(due) } catch (x) { /* as stored */ }
                if (local) { date = isoDay(local); time = pad(local.getHours()) + ':' + pad(local.getMinutes()) }

                // The day of the firing; before the day start (Settings > Date and time) it is still the day before.
                var today = isoDay(at), start = /^(\d\d):([0-5]\d)$/.exec(prefs.day_start || '');
                start = start ? start[1] * 60 + Number(start[2]) : 0;
                if (start <= 360 && at.getHours() * 60 + at.getMinutes() < start) today = isoDay(dayOf(today, -1));

                var locale = dateLocale(prefs.language);
                var format = function (options) { return new Intl.DateTimeFormat(locale, options) };
                var day = date === today ? words[0] : date === isoDay(dayOf(today, 1)) ? words[1]
                  : date > today && date < isoDay(dayOf(today, 7)) ? format({ weekday: 'long' }).format(dayOf(date))
                  : shortDate(date, date.slice(0, 4) !== today.slice(0, 4), prefs.date_format, format);
                if (!time) return day;
                var hm = time.split(':'), hour = Number(hm[0]);
                if (prefs.time_format === '24h') time = pad(hour) + ':' + hm[1];
                if (prefs.time_format === '12h') {
                  var half = format({ hour: 'numeric', hourCycle: 'h12' }).formatToParts(new Date(2026, 0, 1, hour)).filter(function (p) { return p.type === 'dayPeriod' })[0];
                  time = (hour % 12 || 12) + ':' + hm[1] + ' ' + (half ? half.value : hour < 12 ? 'AM' : 'PM');
                }
                return day + ' ' + time;
              }

              // "3 Nov", in the chosen order, with the year only when it is another one.
              function shortDate(date, withYear, order, format) {
                if (order === 'iso') return date;
                var d = dayOf(date), options = { month: 'short', day: 'numeric' };
                if (withYear) options.year = 'numeric';
                var own = format({ year: 'numeric', month: 'numeric', day: 'numeric' }).formatToParts(new Date(2026, 10, 3)).map(function (p) { return p.type });
                own = own.indexOf('year') < own.indexOf('month') ? 'year-month' : own.indexOf('day') < own.indexOf('month') ? 'day-month' : 'month-day';
                if ((order !== 'day-month' && order !== 'month-day') || order === own) return format(options).format(d);
                var month = format({ month: 'short' }).format(d);
                return order === 'day-month' ? d.getDate() + ' ' + month + (withYear ? ' ' + d.getFullYear() : '')
                  : month + ' ' + d.getDate() + (withYear ? ', ' + d.getFullYear() : '');
              }

              // The chosen language with the phone's region where it has one (web/src/lib/i18n/locale.ts); Arabic in Western digits.
              function dateLocale(language) {
                var tags = navigator.languages && navigator.languages.length ? navigator.languages : [navigator.language || 'en'], tag = tags[0];
                if (Object.prototype.hasOwnProperty.call(WORDS, language)) {
                  tag = tags.filter(function (t) { return language === 'zh' ? /^zh(-(hans|cn|sg)\b.*)?$/i.test(t) : language === 'zh-TW' ? traditional(t) : t.toLowerCase().split('-')[0] === language })[0] || language;
                }
                return /^ar\b/i.test(tag) ? tag + '-u-nu-latn' : tag;
              }

              // Traditional Chinese: a Hant tag, or Taiwan, Hong Kong or Macau, never a Hans tag (isTraditionalChineseTag).
              function traditional(tag) {
                var p = tag.toLowerCase().split(/[-_]/);
                if (p[0] !== 'zh' || p.indexOf('hans') >= 0) return false;
                var region = p[1] && p[1].length === 4 ? p[2] : p[1];
                return p.indexOf('hant') >= 0 || region === 'tw' || region === 'hk' || region === 'mo';
              }

              // The moment of a due that names its time zone.
              function zoned(due) {
                var d = due.date.split('-').map(Number), t = due.time.split(':').map(Number), wall = Date.UTC(d[0], d[1] - 1, d[2], t[0], t[1]);
                var f = new Intl.DateTimeFormat('en-US', { timeZone: due.tz, hourCycle: 'h23', year: 'numeric', month: 'numeric', day: 'numeric', hour: 'numeric', minute: 'numeric' });
                var offset = function (ms) {
                  var v = {};
                  f.formatToParts(ms).forEach(function (p) { v[p.type] = Number(p.value) });
                  return Date.UTC(v.year, v.month - 1, v.day, v.hour, v.minute) - ms;
                };
                return new Date(wall - offset(wall - offset(wall)));
              }
    """
}
