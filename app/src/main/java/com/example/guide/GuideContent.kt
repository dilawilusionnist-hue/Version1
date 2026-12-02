package com.example.guide

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.Locale
import org.json.JSONArray

enum class GuideLanguage(val code: String) {
  EN("en"),
  AR("ar");

  companion object {
    fun defaultForDevice(): GuideLanguage =
      if (Locale.getDefault().language.equals("ar", ignoreCase = true)) AR else EN

    fun fromCode(code: String?): GuideLanguage =
      when {
        code.equals("ar", ignoreCase = true) -> AR
        code.equals("en", ignoreCase = true) -> EN
        else -> defaultForDevice()
      }
  }
}

data class TutorialCallout(
  val xPercent: Float,
  val yPercent: Float,
  val label: String,
)

data class LocalizedText(
  val en: String,
  val ar: String,
) {
  fun get(lang: GuideLanguage): String = if (lang == GuideLanguage.AR) ar else en
}

data class GuideStepSpec(
  val number: Int,
  val imageAssetName: String,
  val title: LocalizedText,
  val body: LocalizedText,
  val tip: LocalizedText?,
  val defaultCalloutsEn: List<TutorialCallout>,
  val defaultCalloutsAr: List<TutorialCallout>,
) {
  fun calloutsFor(
    lang: GuideLanguage,
    jsonOverrides: Map<String, List<TutorialCallout>>,
  ): List<TutorialCallout> {
    val overrideList = jsonOverrides[imageAssetName]
    if (!overrideList.isNullOrEmpty()) return overrideList
    return if (lang == GuideLanguage.AR) defaultCalloutsAr else defaultCalloutsEn
  }
}

object GuideContentRepository {

  private const val TUTORIAL_DIR = "tutorial"
  private const val STEPS_JSON_ASSET = "$TUTORIAL_DIR/steps.json"

  /**
   * Parses `assets/tutorial/steps.json` if present:
   * `[{"image":"tutorial_01.png","callouts":[{"x":50,"y":30,"label":"..."}]}]`
   */
  fun loadStepsJsonOverrides(context: Context): Map<String, List<TutorialCallout>> {
    val raw =
      runCatching {
        context.assets.open(STEPS_JSON_ASSET).bufferedReader().use { it.readText() }
      }.getOrNull() ?: return emptyMap()
    return parseStepsJson(raw)
  }

  internal fun parseStepsJson(rawJson: String): Map<String, List<TutorialCallout>> {
    if (rawJson.isBlank()) return emptyMap()
    return runCatching {
      val arr = JSONArray(rawJson)
      val out = LinkedHashMap<String, List<TutorialCallout>>()
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val imgName = obj.optString("image", "").trim()
        if (imgName.isEmpty()) continue
        val calloutArr = obj.optJSONArray("callouts") ?: continue
        val callouts = ArrayList<TutorialCallout>(calloutArr.length())
        for (j in 0 until calloutArr.length()) {
          val cObj = calloutArr.optJSONObject(j) ?: continue
          val x = cObj.optDouble("x", 50.0).toFloat().coerceIn(4f, 96f)
          val y = cObj.optDouble("y", 50.0).toFloat().coerceIn(4f, 96f)
          val label = cObj.optString("label", "").trim()
          if (label.isNotEmpty()) {
            callouts.add(TutorialCallout(xPercent = x, yPercent = y, label = label))
          }
        }
        if (callouts.isNotEmpty()) {
          out[imgName] = callouts
        }
      }
      out
    }.getOrDefault(emptyMap())
  }

  fun loadStepAssetBitmap(context: Context, imageAssetName: String): Bitmap? =
    runCatching {
      context.assets.open("$TUTORIAL_DIR/$imageAssetName").use { stream ->
        BitmapFactory.decodeStream(stream)
      }
    }.getOrNull()

  val STEPS: List<GuideStepSpec> =
    listOf(
      GuideStepSpec(
        number = 1,
        imageAssetName = "tutorial_01.png",
        title = LocalizedText("Welcome to Mind-Print", "مرحباً بك في Mind-Print"),
        body =
          LocalizedText(
            "Photograph a blank white card, black out the phone, and secretly enter a 4-digit PIN on a realistic lock screen.\nMind-Print prints the chosen Bicycle card into the photo while keeping your hand natural.",
            "صوّر ورقة بيضاء فارغة، أطفئ الشاشة، وأدخل رمزاً من 4 أرقام على شاشة القفل.\nيقوم Mind-Print بطباعة ورقة اللعب المختارة داخل الصورة مع الحفاظ على يدك بشكل طبيعي.",
          ),
        tip =
          LocalizedText(
            "Tap the ? icon at the top of the Home screen or open Introduction in Options anytime.",
            "اضغط على علامة ? أعلى الشاشة الرئيسية أو افتح الدليل من الإعدادات في أي وقت.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(30f, 52f, "Performance"),
            TutorialCallout(70f, 52f, "Options"),
            TutorialCallout(50f, 74f, "Offline / Online"),
            TutorialCallout(86f, 12f, "Guide ?"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(30f, 52f, "بدء العرض"),
            TutorialCallout(70f, 52f, "الإعدادات"),
            TutorialCallout(50f, 74f, "أوفلاين / أونلاين"),
            TutorialCallout(86f, 12f, "الدليل ?"),
          ),
      ),
      GuideStepSpec(
        number = 2,
        imageAssetName = "tutorial_02.png",
        title = LocalizedText("Before you start", "قبل أن تبدأ"),
        body =
          LocalizedText(
            "Use a clean blank white-face playing card (no printing on the face).\nHold it flat and straight against a dark matte surface or table.\nMake sure the room has even lighting without harsh glare across the paper.",
            "استخدم ورقة لعب ذات وجه أبيض فارغ تماماً ونظيف.\nامسك الورقة بشكل مستقيم وأمام خلفية داكنة غير لامعة.\nتأكد من وجود إضاءة متوازنة بدون انعكاس قوي على الورقة.",
          ),
        tip =
          LocalizedText(
            "White card on white table fails edge detection — dark cloth, wood, or clothing works best.",
            "الورقة البيضاء على خلفية بيضاء تصعّب تحديد الحواف — الخلفية الداكنة تعطي أفضل نتيجة.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 44f, "Blank white face"),
            TutorialCallout(25f, 22f, "Dark matte background"),
            TutorialCallout(52f, 75f, "Natural finger grip"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 44f, "ورقة بيضاء فارغة"),
            TutorialCallout(25f, 22f, "خلفية داكنة غير لامعة"),
            TutorialCallout(52f, 75f, "مسكة الإصبع الطبيعية"),
          ),
      ),
      GuideStepSpec(
        number = 3,
        imageAssetName = "tutorial_03.png",
        title = LocalizedText("Choose the card (PIN code)", "اختيار الورقة (الرمز السري)"),
        body =
          LocalizedText(
            "Enter 4 digits on the Lock Screen keypad:\n• 0000 = Joker\n• 1st digit (Suit): 1=♠, 2=♥, 3=♣, 4=♦\n• 2nd digit: any digit 0–9 (ignored) • 3rd–4th digits (Rank): 01=A, 02–10, 11=J, 12=Q, 13=K",
            "أدخل 4 أرقام في لوحة القفل:\n• 0000 = الجوكر\n• الرقم 1 (الشكل): 1=♠، 2=♥، 3=♣، 4=♦\n• الرقم 2: أي رقم 0–9 (مُهمَل) • الرقمان 3 و4: 01=A، 02–10، 11=J، 12=Q، 13=K",
          ),
        tip =
          LocalizedText(
            "Example: 4708 = 8♦, 1201 = A♠. Invalid codes shake cleanly as Wrong PIN.",
            "مثال: 4708 = 8♦، 1201 = A♠. الرمز الخاطئ يهتز كرمز قفل حقيقي.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 34f, "4 PIN dots"),
            TutorialCallout(24f, 66f, "Suit + Rank digits"),
            TutorialCallout(76f, 82f, "Backspace"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 34f, "نقاط الرمز الأربعة"),
            TutorialCallout(24f, 66f, "أرقام الشكل والرتبة"),
            TutorialCallout(76f, 82f, "حذف رقم"),
          ),
      ),
      GuideStepSpec(
        number = 4,
        imageAssetName = "tutorial_04.png",
        title = LocalizedText("Camera & Red-to-Green zone", "الكاميرا وإطار الجاهزية"),
        body =
          LocalizedText(
            "Center the blank card inside the 5:7 rectangle until the frame turns from RED to GREEN \"Ready\".\nHints guide you live: \"Not enough light\", \"Use a darker background\", \"Too blurry\", \"Move closer\" / \"Move back\", \"Center the card\", \"Hold it straight\".",
            "ضع الورقة داخل الإطار حتى يتحول من الأحمر إلى الأخضر \"Ready\".\nالإرشادات تساعدك لحظياً: إضاءة ضعيفة، خلفية داكنة، ضبابية، قرّب أو أبعد، وسّط الورقة، أو ثبّتها باستقامة.",
          ),
        tip =
          LocalizedText(
            "A subtle vibration triggers once when the frame locks onto GREEN Ready.",
            "يهتز الهاتف اهتزازة خفيفة عند تحول الإطار إلى الأخضر Ready.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 20f, "Live hint pill"),
            TutorialCallout(50f, 50f, "Red -> Green 5:7 frame"),
            TutorialCallout(84f, 12f, "Flash & Flip"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 20f, "شريط الإرشاد الفوري"),
            TutorialCallout(50f, 50f, "إطار أحمر -> أخضر"),
            TutorialCallout(84f, 12f, "الفلاش وتبديل الكاميرا"),
          ),
      ),
      GuideStepSpec(
        number = 5,
        imageAssetName = "tutorial_05.png",
        title = LocalizedText("Take the photo", "التقاط الصورة"),
        body =
          LocalizedText(
            "Tap the bottom shutter button when Ready — or turn on Auto capture in Options so holding green Ready for 0.5 s captures automatically.\nYou can also pick an existing blank-card photo via Take from Gallery.",
            "اضغط على زر الالتقاط بالأسفل عند الجاهزية — أو فعّل Auto capture من الإعدادات ليتم التصوير تلقائياً بعد 0.5 ثانية.\nيمكنك أيضاً اختيار صورة من المعرض عبر Take from Gallery.",
          ),
        tip =
          LocalizedText(
            "Top buttons cycle Flash (Auto / On / Off) and flip between Back and Front cameras.",
            "الأزرار العلوية تغير وضع الفلاش (تلقائي / تشغيل / إيقاف) أو تبدّل الكاميرا.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 84f, "Shutter button"),
            TutorialCallout(50f, 48f, "Center target"),
            TutorialCallout(16f, 12f, "Back home"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 84f, "زر التصوير"),
            TutorialCallout(50f, 48f, "دائرة التمركز"),
            TutorialCallout(16f, 12f, "رجوع"),
          ),
      ),
      GuideStepSpec(
        number = 6,
        imageAssetName = "tutorial_06.png",
        title = LocalizedText("Reveal flow & Result screen", "مراحل الإظهار وشاشة النتيجة"),
        body =
          LocalizedText(
            "1. Press Volume Down on the captured photo to black out the screen.\n2. Tap the black screen -> enter the 4-digit card PIN.\n3. After Printing/Finishing, your After-unlock wallpaper appears — tap anywhere on it to reveal the Result screen (Retake, Save / Share, Publish or Feed/Story).",
            "1. اضغط زر خفض الصوت لإطفاء الشاشة بالأسود.\n2. اضغط على الشاشة السوداء ثم أدخل الرمز السري.\n3. تظهر خلفية بعد الفتح أولاً — اضغط في أي مكان لتظهر النتيجة مع Retake و Save / Share.",
          ),
        tip =
          LocalizedText(
            "Single-tap the final photo to hide or show controls; double-tap or pinch to zoom.",
            "نقرة واحدة على النتيجة تخفي أو تُظهر الأزرار، ونقرتان للتكبير.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(22f, 84f, "Retake"),
            TutorialCallout(50f, 84f, "Publish / Feed & Story"),
            TutorialCallout(80f, 84f, "Save / Share"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(22f, 84f, "إعادة التصوير"),
            TutorialCallout(50f, 84f, "نشر إنستغرام / ستوري"),
            TutorialCallout(80f, 84f, "حفظ / مشاركة"),
          ),
      ),
      GuideStepSpec(
        number = 7,
        imageAssetName = "tutorial_07.png",
        title = LocalizedText("Gallery & Reset", "المعرض وحذف آخر صورة"),
        body =
          LocalizedText(
            "When Auto-save to gallery is ON, each finished reveal saves automatically to Pictures/Mind-Print as photo_YYYYMMDD_HHMMSS.jpg.\nIn Options, use Add Gallery Pictures to mix older photos into the in-app Photos grid, and Reset & Delete Last Photo to clear the latest trick shot.",
            "عند تفعيل Auto-save to gallery تُحفظ الصورة تلقائياً في مجلد Pictures/Mind-Print.\nفي الإعدادات يمكنك إضافة صور قديمة لـ Photos وحذف آخر صورة عرض عبر Reset & Delete Last Photo.",
          ),
        tip =
          LocalizedText(
            "Auto-save prevents duplicate copies when you later tap Save / Share.",
            "الحفظ التلقائي يمنع تكرار الصورة عند الضغط لاحقاً على Save / Share.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 36f, "Date-grouped Photos"),
            TutorialCallout(30f, 66f, "Add Gallery Pictures"),
            TutorialCallout(50f, 82f, "Reset Last Photo"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 36f, "معرض مرتب بالتاريخ"),
            TutorialCallout(30f, 66f, "إضافة صور قديمة"),
            TutorialCallout(50f, 82f, "حذف آخر صورة"),
          ),
      ),
      GuideStepSpec(
        number = 8,
        imageAssetName = "tutorial_08.png",
        title = LocalizedText("Sharing", "المشاركة على المنصات"),
        body =
          LocalizedText(
            "On the Result screen, tap Save / Share to open Android's share sheet for Facebook, WhatsApp, or any app.\nWhen Online Mode is OFF, tap Feed or Story directly on the Result screen to hand the image straight to the Instagram app.",
            "من شاشة النتيجة اضغط Save / Share لمشاركة الصورة عبر فيسبوك أو أي تطبيق آخر.\nعند إطفاء Online Mode تظهر أزرار Feed و Story لفتح تطبيق إنستغرام مباشرة مع الصورة.",
          ),
        tip =
          LocalizedText(
            "You can also save your Instagram profile @username in Options for quick access.",
            "يمكنك حفظ رابط حسابك على إنستغرام في الإعدادات للفتح السريع.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(34f, 82f, "Instagram Feed"),
            TutorialCallout(56f, 82f, "Instagram Story"),
            TutorialCallout(82f, 82f, "Facebook & All apps"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(34f, 82f, "منشور إنستغرام"),
            TutorialCallout(56f, 82f, "ستوري إنستغرام"),
            TutorialCallout(82f, 82f, "فيسبوك وبقية التطبيقات"),
          ),
      ),
      GuideStepSpec(
        number = 9,
        imageAssetName = "tutorial_09.png",
        title = LocalizedText("Online Mode (Instagram auto-post)", "الوضع أونلاين (النشر التلقائي)"),
        body =
          LocalizedText(
            "Turn ON Online Mode (Instagram) to upload & publish silently in the background right after entering the card PIN.\nFill 4 values in Options -> Instagram publishing:\n1. Instagram User ID & 2. Access Token (Meta Dashboard -> Instagram API).\n3. Cloudinary Cloud Name & 4. Unsigned Upload Preset (Cloudinary Settings -> Upload).",
            "فعّل Online Mode لينشر التطبيق تلقائياً في الخلفية فور إدخال الرمز.\nأدخل 4 قيم في الإعدادات:\n1. Instagram User ID و2. Access Token من لوحة مطوري Meta.\n3. Cloudinary Cloud Name و4. Unsigned Upload Preset من إعدادات الرفع في Cloudinary.",
          ),
        tip =
          LocalizedText(
            "Use Test Instagram & Test Cloudinary before a show. Tokens last 60 days and auto-refresh when older than 24 h; replace them before expiry.",
            "جرّب أزرار الاختبار قبل العرض. التوكن يدوم 60 يوماً ويتجدد تلقائياً بعد 24 ساعة عند النشر.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 34f, "User ID & Token"),
            TutorialCallout(50f, 56f, "Cloudinary Cloud & Preset"),
            TutorialCallout(50f, 78f, "Test Instagram & Cloudinary"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 34f, "معرّف الحساب والتوكن"),
            TutorialCallout(50f, 56f, "بيانات Cloudinary"),
            TutorialCallout(50f, 78f, "أزرار الاختبار والتأكد"),
          ),
      ),
      GuideStepSpec(
        number = 10,
        imageAssetName = "tutorial_10.png",
        title = LocalizedText("Troubleshooting", "حل المشاكل الشائعة"),
        body =
          LocalizedText(
            "• Card not detected / Edges not clear: switch to a darker matte table and hold straight.\n• Not enough light / Too blurry: add steady lighting or tap Flash.\n• Token expired / Publish failed: tap Test Instagram; if expired, generate a new token in Meta dashboard and verify Cloudinary unsigned preset & internet.",
            "• لم يتم اكتشاف الورقة / الحواف غير واضحة: استخدم خلفية داكنة غير لامعة.\n• إضاءة ضعيفة أو ضبابية: حسّن الإضاءة أو ثبّت اليد.\n• انتهاء التوكن أو فشل النشر: أنشئ توكن جديد من لوحة Meta وتأكد من الإنترنت وCloudinary.",
          ),
        tip =
          LocalizedText(
            "Feed aspect ratios like 5:7 or 3:4 are automatically padded to 4:5 during Instagram upload without touching your gallery photo.",
            "يتم تعديل نسبة الصورة لـ 4:5 تلقائياً لنسخة الرفع على إنستغرام دون تغيير صورتك الأصلية.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 30f, "Lighting & Background"),
            TutorialCallout(50f, 54f, "Steady Hold -> Ready"),
            TutorialCallout(50f, 76f, "Token Expiry & Network"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 30f, "الإضاءة والخلفية الداكنة"),
            TutorialCallout(50f, 54f, "الثبات حتى علامة Ready"),
            TutorialCallout(50f, 76f, "صلاحية التوكن والشبكة"),
          ),
      ),
      GuideStepSpec(
        number = 11,
        imageAssetName = "tutorial_11.png",
        title = LocalizedText("Settings overview", "نظرة على الإعدادات"),
        body =
          LocalizedText(
            "• Introduction / How to use: opens this guide.\n• Show ? icon on home screen / Protect guide with app passcode: hides ? for shows or locks the guide.\n• Unlock & After unlock background images: lock keypad & post-PIN wallpapers.\n• Auto capture / Auto-save to gallery / Online Mode (Instagram): camera, saving, and auto-post switches.",
            "• دليل الاستخدام: فتح هذا الشرح.\n• إظهار ? وحماية الدليل بالرمز: إخفاء ? أثناء العرض أو قفل الدليل.\n• صور شاشة القفل وبعد الفتح.\n• التصوير التلقائي / الحفظ التلقائي / الوضع أونلاين.",
          ),
        tip = null,
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 22f, "Guide & ? Visibility"),
            TutorialCallout(50f, 48f, "Lock & After Wallpapers"),
            TutorialCallout(50f, 74f, "Capture, Save & Online"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 22f, "الدليل وإظهار ?"),
            TutorialCallout(50f, 48f, "الخلفيات"),
            TutorialCallout(50f, 74f, "التصوير والحفظ وأونلاين"),
          ),
      ),
      GuideStepSpec(
        number = 12,
        imageAssetName = "tutorial_12.png",
        title = LocalizedText("Performance tips", "نصائح للعرض أمام الجمهور"),
        body =
          LocalizedText(
            "Turn OFF \"Show ? icon on home screen\" before starting your show.\nSet your real phone wallpaper as the After-unlock background image so the phone looks 100% ordinary after entering the PIN.\nPractice Volume Down -> tap black screen -> 4-digit PIN -> tap background until natural.",
            "أوقف خيار \"إظهار ?\" في الشاشة الرئيسية قبل بدء العرض.\nضع صورة شاشة هاتفك الحقيقية في \"خلفية بعد الفتح\" ليبدو الهاتف طبيعياً تماماً.\nتدرّب على تسلسل: خفض الصوت -> نقر الشاشة السوداء -> الرمز -> نقر الخلفية.",
          ),
        tip =
          LocalizedText(
            "In Online Mode, keep both Test buttons green before stepping on stage — your post goes live hands-free right after the PIN.",
            "في الوضع أونلاين تأكد من نجاح اختباري إنستغرام وCloudinary قبل العرض لينشر هاتفك تلقائياً دون لمسه.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 24f, "Hide ? icon before show"),
            TutorialCallout(50f, 52f, "Real phone wallpaper gate"),
            TutorialCallout(50f, 80f, "Silent Volume Down -> PIN"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 24f, "إخفاء ? قبل العرض"),
            TutorialCallout(50f, 52f, "خلفية طبيعية بعد الرمز"),
            TutorialCallout(50f, 80f, "تسلسل خفض الصوت والرمز"),
          ),
      ),
    )
}
