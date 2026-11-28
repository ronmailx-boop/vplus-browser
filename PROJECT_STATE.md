# PROJECT_STATE: Vplus Browser

## Current Focus
APK ראשון מוכן ב-Release latest. הצעד הבא: Ron מתקין את ה-APK ובודק התחברות ל-Google
(console.cloud.google.com). אחר כך: Secret `CLOUDFLARE_API_TOKEN`, מיזוג ל-main (פריסת ה-relay), צימוד ובדיקה מקצה לקצה.

## Decisions
- מנוע GeckoView (לא WebView) כדי שהתחברות עם Google תעבוד.
- המוח הוא Claude Code עצמו (בלי מפתח API); הטלפון מבצע. relay ב-Cloudflare Workers + Durable Object.
- טוקן צימוד נוצר בטלפון; נשמר בסשנים כ-network credential ל-`browser-relay.vplusstudio.app` (הפרוקסי מזריק).
- כלי אישי (sideload), לא Google Play בשלב זה.

## Tasks
- [x] שלד אפליקציה: GeckoView, שורת כתובת, תפריט, שורת סטטוס, כפתור עצור
- [x] תוסף content script: read/find/locate/type/select/scroll/js (נבדק ב-Chromium)
- [x] relay Worker (נבדק מקומית עם wrangler dev וטלפון מדומה)
- [x] `claude/hands.py`
- [x] workflows: Build APK (release "latest"), Deploy relay
- [x] build ירוק ב-Actions (run 4: AGP 9.5.3, Gradle 9.9.3, SDK 37.2, Kotlin 2.4.21, GeckoView 161)
- [ ] בדיקת התחברות Google ב-GeckoView (Ron)
- [ ] פריסת relay + צימוד + בדיקה מקצה לקצה
- [ ] Skill ב-`vplus-skills` + שורה בהוראות הגלובליות, כדי שיעבוד מכל ריפו
- [ ] בהמשך: כרטיסיות, iframes, העלאת קבצים, הורדות
