# Al-Tamam V8 — Phase 93 / CI provenance

مشروع Android Kotlin محلي؛ الاتصال السحابي غير مفعل. لا ترفع قاعدة بيانات فعلية أو مفاتيح أو ملفات توقيع.

## Code On The Go
فك الضغط وافتح المجلد الذي يحتوي settings.gradle.kts ثم ابنِ Debug بالطريقة المعتادة. يمكن تفعيل `-PacceptanceSandbox=true` لبناء نسخة منفصلة عن التطبيق الحالي. لا تحذف التطبيق القديم إذا تعارض التوقيع؛ احفظ نسخة احتياطية أولا.

## GitHub Actions
- Al-Tamam Integration and Test APK: اختبارات المضيف Android (Python/Kotlin) واختبارات PostgreSQL 16 المعزولة تعمل بالتوازي.
- بعد نجاحهما معا يبدأ بناء Android وLint واختبار محاكي Android 35 وتحقق التوقيع وهوية الحزمة `com.altamam.app.acceptance` وبصمة SHA-256. ينشر APK تجريبيا فقط عند نجاح الجميع.
- Cloud PostgreSQL Acceptance: مسار تشخيص يدوي مستقل لنفس اختبارات PostgreSQL. نجاحه وحده لا يعتمد الدمج ولا ينشئ APK.
- لا تستخدم أسرار Supabase أو بيانات حقيقية. لا تعتمد الدمج أو الإصدار الإنتاجي ما لم ينجح مسار التكامل بالكامل.

## رفع شجرة المصادر
المستودع: `https://github.com/bingattban/Al-Tamam-android.git`. فرع الاختبار `test-phase93`. ارفع محتويات مجلد المشروع المفكوك (بما فيها الملفات المخفية `.github` و`.gitignore`) إلى جذر الفرع؛ لا ترفع ملف ZIP. يمكن استخدام أداة الاستيراد المستقلة المرفقة بالتسليم من جهاز مصادق عليه في GitHub. افتح Pull Request إلى main بعد اكتمال الرفع. لا تستخدم force push ولا تدمج قبل نجاح الاختبارات. يشمل التشغيل التلقائي جميع تغييرات الفرع، بما فيها ملفات CI. يحتوي ناتج APK على SHA256SUMS.txt وSOURCE_COMMIT.txt للتحقق من النسخة المختبرة.
