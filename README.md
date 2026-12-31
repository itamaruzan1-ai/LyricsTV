# LyricsTV

אפליקציה לסטרימר (Android TV): משדרים אליה מוזיקה מהאייפון ב-AirPlay, והיא מציגה את המילים על כל המסך, מילה במילה.

- מיקום השיר נמדד מהצליל שיוצא מהרמקולים, כך שעיכובים ברשת לא מזיזים את המילים
- מקורות מילים: [Better Lyrics](https://better-lyrics.boidu.dev), LyricsPlus, [Unison](https://unison.boidu.dev), [LRCLIB](https://lrclib.net)
- שלט: אישור = נגן/השהה, ימינה/שמאלה = שיר הבא/הקודם, למעלה/למטה = תזמון המילים, לחיצה ארוכה על אישור = הגדרות

## ציורים
קובצי PNG ב-`app/src/main/res/drawable-nodpi/`: `note_solo`, `note_1`, `note_2`, `note_3`, `waiting`, `no_lyrics`, `vinyl`, `pause`, `sync`, `logo_wide`. קובץ חסר מוחלף בציור פשוט.

## רישיון
GPL-3.0. קליטת ה-AirPlay מבוססת על [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server) ועל [UxPlay](https://github.com/FDH2/UxPlay), עם שינויים (מדידת הצליל הנשמע ועוצמתו).
פרויקט אישי, ללא קשר ל-Apple.
