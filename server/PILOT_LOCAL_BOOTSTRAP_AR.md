# تجهيز بيئة تشغيل التمام السحابية (مرشح تجريبي)

لا يشغل هذا الدليل أي خدمة ولا يغير قاعدة البيانات. الأمر التالي للفحص المحلي فقط:

```sh
python3 server/cloud_pilot_bootstrap.py --check /var/lib/altamam-pilot
```

يجب استخدام حساب تشغيل مستقل غير إداري ومجلد خارجي حقيقي بصلاحية 0700،
وجميع الملفات أدناه بصلاحية 0600 وملكية الحساب نفسه، دون روابط رمزية أو صلبة.
لا تضعها في المستودع أو GitHub Secrets أو سجلات التشغيل.

- pilot.json: مرجع المشروع المعتمد، اسم DNS للشهادة، منفذ محلي غير مميز،
  وبصمات SHA-256 لشهادة PostgreSQL وشهادة HTTPS ومفتاحها.
- postgres-root.crt: شهادة CA من مصدر موثوق.
- https-chain.pem وhttps-key.pem: شهادة ومفتاح HTTPS متطابقان.
- database-password: كلمة مرور الدور المحدود فقط، دون سطر جديد؛ تقرأ عند الاتصال وليس عند الفحص.
- revoked.txt: سجل إلغاء المفاتيح المهيأ مسبقا وفق آلية RevocationJournal.initialize؛ لا ينشأ تلقائيا عند بدء التشغيل.

مثال بنية ملف pilot.json، القيم مجرد أمثلة يجب استبدالها محليا:

```json
{
  "project_ref": "xxxxxxxxxxxxxxxxxxxx",
  "authority": "pilot.example",
  "port": 8443,
  "ca_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "certificate_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "key_sha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
}
```

الفحص لا يثبت صلاحية الشهادة لاسم المضيف أو عدم انتهائها، ولا صلاحية الحساب
السحابي أو جاهزية المخطط أو سجل الإلغاء. يجب التحقق منها قبل التشغيل.
مكون run_reviewed_child يربط الاستماع محليا فقط (127.0.0.1)، ويحتاج تشغيله
من عملية تحت إشراف Watchdog مع موصل PostgreSQL موثوق. لم يعتمد مسار
الوصول الخارجي أو النشر أو التدقيق الفعلي لصلاحيات الدور بعد. لا يوجد أمر
تشغيل حي في واجهة الفحص. لا تستخدم بيانات إنتاج في الاختبارات.
