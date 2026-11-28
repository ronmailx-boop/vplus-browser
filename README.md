# Vplus Browser

דפדפן אנדרואיד (מנוע GeckoView של Firefox) ש-Claude Code שולט בו מרחוק:
אתה כותב בסשן של Claude Code "הדפדפן פתוח, תגדיר לי X", ו-Claude פותח דפים, קורא, לוחץ ומקליד בטלפון שלך,
ואתה רואה כל צעד בשורת הסטטוס. אין צורך במפתח API.

```
Claude Code (סשן בענן) --HTTPS--> relay (Cloudflare Worker + Durable Object) --WebSocket--> Vplus Browser בטלפון
```

## חלקים
| תיקייה | מה |
|---|---|
| `app/` | אפליקציית Kotlin: WebView של GeckoView, שורת כתובת, שורת סטטוס של Claude, כפתור עצור |
| `app/src/main/assets/agent/` | תוסף מובנה (content script): קורא את הדף, ממספר אלמנטים, מקליד, בוחר, גולל |
| `relay/` | Worker ב-`browser-relay.vplusstudio.app`: מעביר פקודות ותשובות; שומר רק SHA-256 של הטוקן |
| `claude/hands.py` | הכלי שסשן Claude Code מריץ (`python3 claude/hands.py --help`) |

## התקנה (פעם אחת)
1. Secret `CLOUDFLARE_API_TOKEN` בריפו (תבנית Edit Cloudflare Workers, Zone `vplusstudio.app`) → מיזוג ל-main פורס את ה-relay.
2. Actions → "Build APK" → בדף ה-Release **latest** מורידים `vplus-browser.apk` ומתקינים.
3. באפליקציה: ⋮ → "צימוד עם Claude Code" → העתק. Claude מבקש את הטוקן דרך טופס מאובטח (לא בצ'אט).
   הטלפון הראשון שמתחבר נצמד; איפוס צימוד: להעלות את `PAIRING_EPOCH` ב-`relay/wrangler.jsonc` ולפרוס.

## בטיחות
- סיסמאות וקודי אימות: רק אתה מקליד. הסקריפט מסרב לקרוא או למלא שדה password.
- לחיצה על כפתורים כמו שלח/תשלום/מחיקה/פרסום מציגה דיאלוג אישור בטלפון; Claude שואל גם בצ'אט לפני כל שינוי.
- כפתור **עצור** חוסם כל פקודה עד "המשך". השליטה פועלת רק כשהאפליקציה פתוחה על המסך.
- חתימת ה-APK: מפתח sideload שנוצר ב-Actions ונשמר ב-cache (לא בריפו). אם ה-cache נמחק (7 ימים בלי build),
  ה-build הבא ייחתם במפתח חדש וצריך להסיר ולהתקין מחדש.
