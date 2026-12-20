# WeParty Red Packet Local (WePartyBagLocal)

موديول LSPosed متقدّم لجمع **الأظرف الحمراء (Red Packets / Red Packet Rain)** في تطبيق **WeParty** (`com.adealink.wepartty`) **على جوالك حصرياً**، بدون أي اتصال بسيرفر خارجي. يعتمد نفس المعمارية القوية (`JourneyQueue + ReadyAlarm + BackgroundCollector + BackgroundHost` + الزر العائم + مزامنة Firebase الاختيارية).

## البناء والتثبيت
1. افتح المجلد بـ Android Studio، وخلّي **Gradle JDK = 17** (أو أحدث).
2. Build > Build APK، وثبّت الـ APK.
3. فعّله بـ LSPosed مع تحديد حزمة `com.adealink.wepartty`، ثم أوقف التطبيق بالكامل (Force stop) وافتحه من جديد.
4. سيظهر زر عائم على الشاشة الرئيسية وشاشة الغرفة:
   - **ضغطة**: تشغيل / إطفاء المساعد (`الجمع شغّال • WeParty` / `الجمع مطفي • WeParty`)
   - **ضغطة طويلة**: تبديل **وضع دخول الغرفة (WS)** لعرض الحالة وعدد المحاولات.

## كيف بيشتغل
1. **الحدث**: بانر أو إشعار الظرف الأحمر (Red Packet / Red Packet Rain) يُلتقط عبر Hook على `Gson.fromJson` أو رسائل Tencent IM، ويستخرج `roomId` و`roomUid` و`redPacketId`.
2. **العدّاد والتوقيت**: يتم جلب حالة الغرفة والظرف (عبر دوال Retrofit المعكوسة) لمعرفة وقت الفتح والعدّاد بدقة.
3. **الاستلام**: إرسال طلب استلام الظرف (`redpacket/grab` أو ما يقابلها في WeParty) باللحظة المثالية (+0ms إلى التوقيت).
4. **الخلفية والبقاء**: استخدام خدمة الغرفة المستعارة (`KeepForegroundService`) والمنبّهات الدقيقة لمنع السبات (Doze Mode).

## الحزمة المستهدفة
- `com.adealink.wepartty`
