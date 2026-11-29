# PROJECT_STATE: Vplus Browser

## Current Focus
**29.11.2026: גרסה מלאה עובדת ומותקנת אצל Ron.** הכול ממוזג ל-main; ה-Skill `vplus-browser` מעודכן ב-claude.ai ובהוראות הגלובליות.
יכולות: גלישה (GeckoView, התחברות Google), כרטיסיות, מצב נייד/מחשב, גודל טקסט לכל אתר, הורדות והעלאות, iframes,
פייסבוק נשאר בדפדפן, פאנל Claude (שורה כחולה) עם כפתור "שלח הצעה ↑", ושליטה מרחוק מכל סשן ("הדפדפן פתוח").
**הצעד הבא:** משימות אמיתיות דרך הדפדפן (Play Console, YouTube Studio, Google Cloud). אין פיצ'רים פתוחים.
לקחים: Cloudflare חוסם User-Agent של Python-urllib; pings של OkHttp לא נענים ב-DO עם hibernation (heartbeat טקסטואלי);
אנדרואיד הורג את תהליך התוכן של Gecko ברקע (onKill/onCrash -> recover); גודל הטקסט הוא הגדרה אחת לכל המנוע;
חיבור מתוך iframe עם sandbox מקריס את המנוע; המסך של Ron צר (342 נקודות), ומתחת ל-320 אתרים נשברים.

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
- [x] בדיקת התחברות Google ב-GeckoView (Ron): עובד, כולל Cloud Console
- [x] פריסת relay + צימוד + בדיקה מקצה לקצה (28.11: read + click + shot ב-Cloud Console)
- [x] Skill ב-`vplus-skills` + שורה בהוראות הגלובליות, כדי שיעבוד מכל ריפו
- [x] כרטיסיות (28.11, נבדק מרחוק: tab-new, read, tab-switch, tab-close)
- [x] העלאת קבצים (28.11: בורר קבצים בטלפון + פקודת upload; נבדק ב-tinypng)
- [x] גודל טקסט **לכל אתר** בצביטה 100–200% (נשמר לפי אתר, בלי פתיחה מחדש) + פקודות mode/textsize (28.11)
  - לקח: הגדלת טקסט גלובלית שוברת את פייסבוק (רוחב מחושב בטעינה); גם CSS zoom, ‏meta viewport ו-density override
    לא עובדים טוב בפייסבוק: הטלפון של Ron רוחבו 342 נקודות בלבד, ומתחת ל-320 אתרים נשברים. לכן גודל נפרד לכל אתר.
- [x] קישורי אפליקציות (28.11): פייסבוק נשאר בדפדפן (upsell נחסם, פס "פתיחת האפליקציה" מוסתר לפי טקסט);
  פתיחה עצמית של אפליקציה בלי לחיצה נחסמת; tel/mailto/whatsapp בלחיצה נפתחים; אחרים שואלים קודם.
- [x] relay: מתעלם מחיבורים מתים ולא קורס (1101), ‏28.11
- [x] פאנל Claude (29.11): claude.ai/code בחצי התחתון; לחיצה על השורה הכחולה פותחת/סוגרת, לחיצה ארוכה = פאנל גדול.
  חלונות קופצים מהפאנל נשארים מקושרים (התחברות Google ל-claude.ai עובדת). כשהפאנל פתוח הטקסט 100% (הגדרת גודל
  טקסט היא אחת לכל המנוע). המקלדת לא מכסה (IME insets, edge-to-edge). כפתור "שלח הצעה ↑" שולח את התגובה המוצעת
  (באתר הנייד החץ מוסתר כשהתיבה ריקה). פקודות `--panel` נותנות לי גישה לפאנל.
- [x] הורדות (29.11): נשמרות ב-Downloads/Vplus Browser (MediaStore), הודעה עם "פתח", רשימה בתפריט, `downloads`/`getdownload` (נבדק)
- [x] גודל טקסט בשיחה עם Claude 100–150% (צביטה בפאנל / תפריט / `paneltext`)
- [x] iframes (29.11): הסקריפט רץ גם בחלונות פנימיים (לא זעירים, לא sandboxed/opaque, לא about:blank, עד 10 לדף);
  read מאחד את כולם במספור אחד; click/type/select/scroll/upload מנותבים לחלון הנכון, לחיצה במיקום מחושב (רמה אחת).
  לקח: חיבור מתוך iframe עם sandbox (MDN) הקריס את המנוע בלי שגיאת Java. נבדק: example.org מוטמע + MDN (5 חלונות).
- [x] 29.11: העלאה מהגלריה עובדת (קבצי content:// מועתקים ל-cache לפני שמעבירים למנוע; נבדק בפאנל Claude);
  הצעה ארוכה בפאנל מוצגת במלואה עם "שלח ↑" ו-"✎ ערוך".
- [x] 29.11: סרטוני Reels בפייסבוק: האתר לנייד שולח אותם רק לאפליקציה (דף לבן). כשפייסבוק מנסה לפתוח אפליקציה בלי לחיצה,
  הכרטיסייה עוברת לבד לתצוגת מחשב וטוענת שוב (נבדק: story.php -> /reel/ עם וידאו). כפתור "חזרה" בסרגל סוגר כרטיסייה בלי היסטוריה.
- [x] 29.11 (0.1.39–0.1.42): מספר גרסה בראש התפריט וב-`info` (`version`); רצועה כחולה מאחורי שורת הסטטוס (edge-to-edge
  התעלם מ-statusBarColor והשעה הלבנה נעלמה על לבן); Reels/סרטונים/story.php/share של פייסבוק עוברים לתצוגת מחשב מיד
  ב-onLocationChange (פייסבוק לא תמיד מנסה לפתוח אפליקציה, אז הדף נשאר לבן); אחרי שינוי גודל טקסט הדף מקבל אירוע
  resize (פייסבוק נשאר צר אחרי סגירת השיחה). נבדק: Reel נפתח, הפיד ברוחב מלא (342) אחרי סגירת השיחה.
