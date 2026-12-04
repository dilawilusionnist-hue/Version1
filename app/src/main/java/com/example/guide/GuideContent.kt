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

data class GuideActionLink(
  val label: LocalizedText,
  val url: String,
)

data class GuideCopySnippet(
  val label: LocalizedText,
  val value: String,
)

data class GuideChecklistItem(
  val id: String,
  val label: LocalizedText,
)

data class GuideStepSpec(
  val number: Int,
  val imageAssetName: String,
  val title: LocalizedText,
  val body: LocalizedText,
  val tip: LocalizedText?,
  val defaultCalloutsEn: List<TutorialCallout>,
  val defaultCalloutsAr: List<TutorialCallout>,
  val moreDetails: LocalizedText? = null,
  val actionLinks: List<GuideActionLink> = emptyList(),
  val copySnippets: List<GuideCopySnippet> = emptyList(),
  val checklistItems: List<GuideChecklistItem> = emptyList(),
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
            "Tap the bottom shutter button when Ready — or turn on Auto capture in Options so holding green Ready for 0.5 s captures automatically.",
            "اضغط على زر الالتقاط بالأسفل عند الجاهزية — أو فعّل Auto capture من الإعدادات ليتم التصوير تلقائياً بعد 0.5 ثانية.",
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
            "1. اضغط زر خفض الصوت لإطفاء الشاشة بالأسود.\n2. اضغط على الشاشة السوداء ثم أدخل الرمز السري.\n3. بعد المعالجة تظهر خلفية بعد الفتح أولاً — اضغط في أي مكان لتظهر شاشة النتيجة مع Retake و Save / Share وأزرار النشر أو Feed/Story.",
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
            "On the Result screen, manual share buttons (Feed, Story, Facebook, and Save / Share) always let you send the photo directly to Instagram, Facebook, or Android's share sheet.\nWhen background publishing succeeds, top badges show live status — tap \"FB Published ↗\" to open the live Facebook post in browser or Facebook app.",
            "في شاشة النتيجة، تتوفر دائماً أزرار المشاركة اليدوية (Feed وStory وFacebook وSave / Share) لإرسال الصورة مباشرة.\nعند نجاح النشر التلقائي يظهر شريط الحالة في الأعلى — اضغط على \"FB Published ↗\" لفتح المنشور مباشرة على فيسبوك.",
          ),
        tip =
          LocalizedText(
            "Save your Instagram @username link in Options for quick profile access after the show.",
            "يمكنك حفظ رابط حسابك على إنستغرام في الإعدادات للفتح السريع بعد العرض.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(30f, 82f, "IG Feed & Story"),
            TutorialCallout(58f, 82f, "Facebook & System Share"),
            TutorialCallout(50f, 16f, "Live IG & FB status pills"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(30f, 82f, "منشور وستوري إنستغرام"),
            TutorialCallout(58f, 82f, "فيسبوك ومشاركة النظام"),
            TutorialCallout(50f, 16f, "حالة النشر الفوري"),
          ),
      ),
      GuideStepSpec(
        number = 9,
        imageAssetName = "tutorial_09.png",
        title = LocalizedText("Instagram & Cloudinary Setup (v27.0)", "إعداد إنستغرام وCloudinary (إصدار v27.0)"),
        body =
          LocalizedText(
            "Enable Online Mode in Options to publish silently right after entering the PIN (uploads ONCE to Cloudinary, then posts in parallel to Instagram and/or Facebook Page):\n1. Switch Instagram to a Professional account (Creator or Business).\n2. Open Meta Developers -> Graph API v27.0 -> generate an OAuth User Access Token (IGAA... or EAA..., 50+ chars — never a 32-char App Secret) with instagram_business_basic & instagram_business_content_publish (and pages_manage_posts if posting to Facebook Page).\n3. Paste Token in Options (leave User ID empty — Test Instagram resolves it via /v27.0/me).\n4. Enter Cloudinary Cloud Name + Unsigned Upload Preset (Settings -> Upload -> Signing Mode: Unsigned).",
            "فعّل Online Mode من الإعدادات للنشر الصامت تلقائياً فور إدخال الرمز (رفع لمرة واحدة على Cloudinary ثم نشر متوازٍ إلى إنستغرام و/أو صفحة فيسبوك):\n1. حوّل حساب إنستغرام إلى حساب احترافي (Business أو Creator).\n2. افتح Meta Developers -> إصدار Graph API v27.0 -> أنشئ OAuth Access Token طويل يبدأ بـ IGAA... أو EAA... (لا تستخدم 32-char App Secret) بصلاحيات instagram_business_basic و instagram_business_content_publish (مع pages_manage_posts عند النشر لصفحة فيسبوك).\n3. الصق التوكن في الإعدادات (يمكنك ترك User ID فارغاً وسيجلبه Test Instagram تلقائياً عبر /v27.0/me).\n4. أضف Cloudinary Cloud Name و Unsigned Upload Preset من Settings -> Upload.",
          ),
        tip =
          LocalizedText(
            "Verify green Connected chips with Test Instagram and Test Cloudinary before stepping on stage. IG tokens refresh automatically between 24 h and 60 d.",
            "تأكد من ظهور Connected باللون الأخضر عبر Test Instagram و Test Cloudinary قبل العرض. يتجدد توكن إنستغرام تلقائياً بين 24 ساعة و60 يوماً.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 22f, "Graph API v27.0 selector"),
            TutorialCallout(50f, 44f, "IGAA / EAA Access Token"),
            TutorialCallout(50f, 64f, "Cloudinary Unsigned Preset"),
            TutorialCallout(50f, 82f, "Test IG & Test Cloud"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 22f, "اختيار إصدار Graph API v27.0"),
            TutorialCallout(50f, 44f, "توكن IGAA / EAA الصحيح"),
            TutorialCallout(50f, 64f, "إعداد Cloudinary Unsigned"),
            TutorialCallout(50f, 82f, "زر Test IG و Test Cloud"),
          ),
        moreDetails =
          LocalizedText(
            "• Token Hosts: IGAA... tokens automatically route to graph.instagram.com/v27.0; EAA... tokens route to graph.facebook.com/v27.0.\n• Never paste the 32-character hex Meta App Secret — Mind-Print detects it locally before sending any request.\n• Aspect Ratio: 5:7 photos are padded cleanly to 4:5 only on the uploaded Feed copy; your local Pictures/Mind-Print photo stays untouched.\n• Story vs Feed: switch between Feed and Story inside Options anytime.",
            "• مسار الاستضافة: توكن IGAA... يعمل تلقائياً عبر graph.instagram.com/v27.0 وتوكن EAA... عبر graph.facebook.com/v27.0.\n• لا تضع App Secret المكون من 32 حرفاً — يفحص التطبيق الصيغة محلياً قبل الإرسال.\n• نسبة العرض: تتم ملاءمة منشورات Feed إلى 4:5 عند الرفع فقط دون تعديل النسخة المحفوظة في معرض هاتفك.\n• يمكنك التبديل بين Feed و Story من الإعدادات في أي وقت.",
          ),
        actionLinks =
          listOf(
            GuideActionLink(LocalizedText("Open Meta Developers", "فتح Meta Developers"), "https://developers.facebook.com"),
            GuideActionLink(LocalizedText("Open Cloudinary", "فتح Cloudinary"), "https://cloudinary.com/console"),
            GuideActionLink(LocalizedText("Open Instagram", "فتح إنستغرام"), "https://www.instagram.com"),
          ),
        copySnippets =
          listOf(
            GuideCopySnippet(
              LocalizedText("Copy IG Scopes", "نسخ صلاحيات إنستغرام"),
              "instagram_business_basic,instagram_business_content_publish",
            ),
            GuideCopySnippet(
              LocalizedText("Copy IG API v27.0 Path", "نسخ مسار IG API v27.0"),
              "https://graph.instagram.com/v27.0/me",
            ),
          ),
        checklistItems =
          listOf(
            GuideChecklistItem(
              id = "ig_pro_account",
              label = LocalizedText("Instagram converted to Professional (Creator / Business)", "تحويل حساب إنستغرام إلى احترافي (Creator أو Business)"),
            ),
            GuideChecklistItem(
              id = "ig_token_v27",
              label = LocalizedText("Generated v27.0 IGAA / EAA token and Test Instagram turned green", "إنشاء توكن v27.0 ونجاح Test Instagram باللون الأخضر"),
            ),
            GuideChecklistItem(
              id = "cloudinary_unsigned",
              label = LocalizedText("Set Cloud Name + Unsigned Upload Preset and Test Cloudinary passed", "ضبط Cloudinary Unsigned ونجاح Test Cloudinary"),
            ),
          ),
      ),
      GuideStepSpec(
        number = 10,
        imageAssetName = "tutorial_10.png",
        title = LocalizedText("Facebook Page (v27.0) & Troubleshooting", "صفحة فيسبوك (v27.0) وحل المشاكل"),
        body =
          LocalizedText(
            "Connect your Facebook Page using Graph API v27.0:\n1. Open Graph API Explorer -> select your App -> set version to v27.0.\n2. Under Permissions select pages_show_list, pages_read_engagement, and pages_manage_posts.\n3. Generate a Page Access Token (or User Token with those permissions) and paste your numeric Page ID + Token in Options -> Test Facebook exchanges and verifies the Page token.\n• Troubleshooting: Error 190 = expired/invalid token; Error 200 = missing Page permission; Error 80001 / offline = queued by WorkManager and retried safely without duplicate posts.",
            "لربط صفحة فيسبوك عبر Graph API v27.0:\n1. افتح Graph API Explorer واختر تطبيقك ثم حدد الإصدار v27.0.\n2. اختر الصلاحيات: pages_show_list و pages_read_engagement و pages_manage_posts.\n3. انسخ رقم Page ID والتوكن والصقهما في الإعدادات — يقوم Test Facebook بالتحقق واستبدال Page Token الصحيح تلقائياً.\n• حل المشاكل: خطأ 190 = التوكن منتهي أو غير صالح؛ خطأ 200 = نقص صلاحيات الصفحة؛ خطأ 80001 أو انقطاع الشبكة = يُعاد إرسال المهمة تلقائياً عبر WorkManager دون تكرار النشر.",
          ),
        tip =
          LocalizedText(
            "Green Connected appears ONLY after Mind-Print verifies real Page access and pages_manage_posts on v27.0.",
            "يظهر مؤشر Connected باللون الأخضر فقط بعد التحقق الفعلي من صلاحيات الصفحة و pages_manage_posts على الإصدار v27.0.",
          ),
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 22f, "Page ID & v27.0 API"),
            TutorialCallout(50f, 48f, "Required 3 Page Scopes"),
            TutorialCallout(50f, 70f, "Connected / Error 190-200-80001"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 22f, "معرّف الصفحة و v27.0"),
            TutorialCallout(50f, 48f, "صلاحيات الصفحة الثلاث"),
            TutorialCallout(50f, 70f, "حالة الاتصال وأكواد 190/200/80001"),
          ),
        moreDetails =
          LocalizedText(
            "• Automatic Page Token Exchange: When you paste a User Token, Mind-Print calls GET /v27.0/{pageId}?fields=access_token (and /v27.0/me/accounts fallback) to obtain the true Page Access Token.\n• Permission Audit: Before saving Connected, the client checks /v27.0/me/permissions and confirms pages_show_list, pages_read_engagement, and pages_manage_posts are granted.\n• Camera & Scan: If you see \"Card not detected\", use a darker matte table and keep overhead glare off the blank card face.",
            "• جلب توكن الصفحة تلقائياً: عند إدخال User Token يتصل التطبيق بـ GET /v27.0/{pageId}?fields=access_token و /v27.0/me/accounts لاستخراج Page Access Token الصحيح.\n• فحص الصلاحيات: يتأكد التطبيق من منح الصلاحيات الثلاث فعلياً عبر /v27.0/me/permissions قبل إظهار الحالة الخضراء.\n• فحص الكاميرا: إذا ظهر خطأ اكتشاف الورقة، استخدم خلفية داكنة غير لامعة مع تجنب انعكاس الضوء على الورقة.",
          ),
        actionLinks =
          listOf(
            GuideActionLink(LocalizedText("Open Meta Developers", "فتح Meta Developers"), "https://developers.facebook.com"),
            GuideActionLink(LocalizedText("Open Graph API Explorer", "فتح أداة Graph API"), "https://developers.facebook.com/tools/explorer/"),
          ),
        copySnippets =
          listOf(
            GuideCopySnippet(
              LocalizedText("Copy FB Page Scopes", "نسخ صلاحيات صفحة فيسبوك"),
              "pages_show_list,pages_read_engagement,pages_manage_posts",
            ),
            GuideCopySnippet(
              LocalizedText("Copy FB API v27.0 Path", "نسخ مسار FB API v27.0"),
              "https://graph.facebook.com/v27.0/me/accounts",
            ),
          ),
        checklistItems =
          listOf(
            GuideChecklistItem(
              id = "fb_page_id",
              label = LocalizedText("Copied numeric Facebook Page ID into Options", "نسخ معرّف صفحة فيسبوك الرقمي في الإعدادات"),
            ),
            GuideChecklistItem(
              id = "fb_perms_v27",
              label = LocalizedText("Granted pages_show_list, pages_read_engagement, pages_manage_posts on v27.0", "منح صلاحيات pages_show_list و pages_read_engagement و pages_manage_posts"),
            ),
            GuideChecklistItem(
              id = "fb_test_green",
              label = LocalizedText("Tapped Test Facebook and confirmed green Connected status", "نجاح اختبار Test Facebook وظهور Connected باللون الأخضر"),
            ),
          ),
      ),
      GuideStepSpec(
        number = 11,
        imageAssetName = "tutorial_11.png",
        title = LocalizedText("Settings overview", "نظرة على الإعدادات"),
        body =
          LocalizedText(
            "• Introduction / How to use: open this guide anytime.\n• Show ? icon & Protect guide with passcode: hide ? for shows or lock the guide.\n• Wallpapers: lock keypad & after-unlock reveal backgrounds.\n• Camera & Save: Auto capture + Auto-save to Pictures/Mind-Print.\n• Instagram & Facebook Page publishing: encrypted Keystore storage, independent Connected chips, test buttons, and Clear Credentials.",
            "• دليل الاستخدام وإعدادات إظهار/قفل رمز ?.\n• خلفيات شاشة القفل وبعد الفتح.\n• التصوير والحفظ التلقائي.\n• النشر على إنستغرام وصفحة فيسبوك: حفظ مشفّر في Keystore وحالة اتصال مستقلة وأزرار الاختبار ومسح البيانات.",
          ),
        tip = null,
        defaultCalloutsEn =
          listOf(
            TutorialCallout(50f, 22f, "Guide & ? Visibility"),
            TutorialCallout(50f, 48f, "Wallpapers & Capture"),
            TutorialCallout(50f, 74f, "IG + FB Publishing & Tests"),
          ),
        defaultCalloutsAr =
          listOf(
            TutorialCallout(50f, 22f, "الدليل وإظهار ?"),
            TutorialCallout(50f, 48f, "الخلفيات والتصوير"),
            TutorialCallout(50f, 74f, "النشر لإنستغرام وفيسبوك"),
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
