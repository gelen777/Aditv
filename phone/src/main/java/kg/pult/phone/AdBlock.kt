package kg.pult.phone

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Ad blocker for the PultTV browser: blocks ad networks, video ads inside players (VAST/VPAID),
 * trackers and betting/casino banners. Players then skip straight to the film.
 */
object AdBlock {
    @Volatile var blocked = 0

    private val HOSTS = listOf(
        // video ads in online players
        "moviead", "umwiba", "videoroll", "betweendigital", "adhigh", "vadideo", "otm-r", "buzzoola", "aniview",
        "imasdk.googleapis", "adlook", "relap", "adwile", "advmusic", "vidroll", "hilltopads", "realsrv", "exoclick",
        // ad networks
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google", "adfox", "an.yandex", "yandex.ru/ads",
        "ads.adfox", "adriver", "adnxs", "criteo", "taboola", "outbrain", "popads", "propellerads", "adsterra",
        "clickadu", "onclkds", "onclickads", "push-notifications", "pushwhy", "richpush", "mgid", "directadvert",
        "marketgid", "admitad", "trafficfactory", "trafficjunky", "juicyads", "adcash", "a-ads",
        // trackers
        "mc.yandex", "google-analytics", "googletagmanager", "top-fwz1.mail.ru", "counter.yadro", "tns-counter",
        "scorecardresearch", "hotjar", "liveinternet.ru/hit",
        // betting / casino banners common on video sites
        "1xbet", "1xstavka", "pin-up", "pinup", "melbet", "mostbet", "vavada", "joycasino", "fonbet", "leon.ru", "winline"
    )
    private val PATHS = Regex("(/vast[/?.]|vast\\.xml|/vpaid|vpaid\\.js|/preroll|/ads?/|/adv/|/banner[s]?/|/popunder)", RegexOption.IGNORE_CASE)

    fun isAd(url: String): Boolean {
        val u = Uri.parse(url)
        val host = (u.host ?: return false).lowercase()
        if (HOSTS.any { host.contains(it) || url.contains(it, true) && it.contains('/') }) return true
        return PATHS.containsMatchIn(u.path.orEmpty())
    }

    /** Empty answer instead of the ad. */
    fun empty(): WebResourceResponse {
        blocked++
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    /** Hides ad blocks left on the page (cosmetic). */
    const val CSS_JS =
        "(function(){try{var s=document.createElement('style');s.textContent=" +
            "'.adsbygoogle,ins.adsbygoogle,[id^=\"yandex_rtb\"],[id^=\"adfox\"],[class*=\"adfox\"],[id*=\"google_ads\"],[class^=\"banner-\"],[id^=\"banner-\"],div[class*=\"popunder\"]{display:none!important}';" +
            "(document.head||document.documentElement).appendChild(s);}catch(e){}})();"
}
