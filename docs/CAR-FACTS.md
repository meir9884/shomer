# עובדות על הרכב שנלמדו בדרך הקשה

- רכב: BYD Seal U DM-i, DiLink 3.0, Snapdragon 665 (4 ליבות חסכוניות 0-3 בקיבולת 572, ו-4 מהירות 4-7), Adreno 610.
- עומס בסיס של הרכב במנוחה ~30% (vrassistant ו-system_server של BYD).
- ה-Core רץ כ-shell דרך `app_process`; צריך את `/system/lib64` ב-`java.library.path` (בשביל `libbmmcamera_jni.so`). ActivityThread חייב להיווצר על ה-Looper הראשי.
- **מצלמה:** `AVMCamera(0)` נותן פס 5120×960 בסדר אחורית, שמאל, ימין, קדמית (כל אריח 1280×960). המקודד מקבל רוחב עד 4096, לכן רשת 2×2. חותמות הזמן של ה-HAL במילישניות — להשתמש ב-`System.nanoTime`.
- **קריטי:** השירות `bmmcameraserver` משרת 2 לקוחות במקביל. סגירה של המצלמה שלנו בזמן שהרכב פותח את הרוורס הפילה אותו והמסך השחיר. לכן ההקלטה ממשיכה ברוורס, ואין סגירה תוך 3 שניות משינוי הילוך.
- המאזין של תיבת ההילוכים של BYD קורס כ-shell, לכן קוראים הילוך רק כשה-ACC דלוק.
- זווית הגה: `BYDAutoBodyworkDevice.getSteeringWheelValue(1)` (מעלות של ההגה, ימינה חיובי). יחס ההיגוי שכויל: 18.35. בסיס גלגלים 2.765 מ׳.
- **תא מטען:** `getBackDoorOpenedHeight()` הוא גובה הפתיחה השמור של הדלת החשמלית (למשל 96), לא מצב פתוח/סגור. בלוג של BYD: `The height when back door opened is 96` גם כשהתא סגור. מצב אמיתי: `BYDAutoBodyworkDevice.getDoorState(6)` (דלת מטען) — 0 סגור, 1 פתוח.
- `lmh-dcvs` ב-thermal אינו טמפרטורה.
- ב-`adb shell` אסור `pkill -f shomer.core` — זה הורג את ה-shell עצמו.
- OverDrive נמחקה; ההקלטות שלה נשמרו ב-`/sdcard/Overdrive`. גיבוי לפני ניקוי ב-`shomer-builds/car-backup-2026-12-16`.
- מסך BYD ב-360: חלונית הרוורס ב-(818,86)–(1918,900) במסך 1920×1000 בערך, ומוצגת במראה.
- **אתחול:** BYD מדלגת על שידורים לאפליקציות שאינן ב-`ssc_whitelist` (`ssc_skip receiver … com.shomer.app`). ברשימה הייתה רק `com.overdrive.app`. שידורי התעוררות: `BOOT_COMPLETED` (כולל `from_quickboot`), `com.byd.action.ACC_ON` / `IGN_ON`.
- **GPS:** שבב הרכב נועל לוויינים, אבל בקשות מיקום מתהליך ה-shell (UID 2000) נדחות ב-appops. חבילת ההקשר `"android"` לא תואמת ל-UID 2000; החבילה הנכונה היא `com.android.shell`.
- **zrok אחרי כיבוי פתאומי:** השם השמור עלול להישאר תפוס ע״י מזהה שיתוף ישן (`in use by share '…'`).
- **ACC-OFF ב-DiLink 3:** ‏AOSP Doze/`deviceidle` לא מחזיק את התהליך. צריך את רשימות BYD (`accmodemanager`, `byd_datacached`/`bg_datacache`, `content://com.byd.appstartup/whitelist`, `ssc_whitelist`). אחרי כיבוי `PowerManager` במצב Asleep ו-`userActivity` מתעלמים ממנו — קודם `wakeUp`. `settings get global wifi_on` יכול להישאר 1 כשהרדיו או wlan0 כבויים.
- **WifiLock ב-shell:** `createPackageContext` עלול להחזיר `applicationContext == null`. קריאה ל-`getSystemService` דרכו זורקת NPE והנעילה לא נתפסת.
- **`com.byd.vrassistant`:** חבילת SYSTEM|PERSISTENT, uid 1000. `am force-stop` לא הורג אותה, ו-`appops RECORD_AUDIO ignore` לא משפיע. `pm disable-user` לבד משאיר את `NeuVoiceService` רץ. כיבוי מאומת: קודם `pm disable-user --user 0 com.byd.vrassistant`, אחר כך `am stopservice -n com.byd.vrassistant/.NeuVoiceService`. הדלקה: קודם `pm enable com.byd.vrassistant`, אחר כך `am start-foreground-service -n com.byd.vrassistant/.NeuVoiceService`. כבוי רק כש-`NeuVoiceService` לא רץ.
