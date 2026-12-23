package io.github.wheezyturbo.halflight

import android.content.Context
import android.util.Size
import io.github.wheezyturbo.halflight.camera.Source

enum class Res(val label: String, val size: Size) {
    UHD("4K", Size(3840, 2160)),
    GATE("Open gate", Size(3264, 2448)),
    FHD("1080p", Size(1920, 1080)),
    HD("720p", Size(1280, 720)),
}

enum class Codec(val label: String, val mime: String, val tenBit: Boolean) {
    HEVC10("H.265 10-bit", "video/hevc", true),
    HEVC("H.265", "video/hevc", false),
    AVC("H.264", "video/avc", false),
}

enum class Scope(val label: String) { OFF("Off"), WAVE("Waveform"), PARADE("RGB parade"), HISTOGRAM("Histogram") }

enum class Guide(val label: String, val ratio: Float) {
    OFF("Off", 0f), REEL("9:16", 9f / 16), SQUARE("1:1", 1f), POST("4:5", 4f / 5), WIDE("1.85", 1.85f), SCOPE("2.39", 2.39f),
}

/** Every choice the user can make. Kept between launches. */
data class Settings(
    val introDone: Boolean = false,
    val lensKey: String = "",
    val res: Res = Res.UHD,
    val fps: Int = 24,
    val source: Source = Source.LOG,
    val codec: Codec = Codec.HEVC10,
    val mbps: Int = 100,
    val allIntra: Boolean = false,
    /** Frame rate the file plays at. 0 means real time. */
    val slowTo: Int = 0,

    val lookId: String = "clean",
    /** True puts the look into the file. False saves flat log and only shows the look. */
    val bake: Boolean = true,
    /** Only matters while saving log: show the look, or the flat picture itself. */
    val showLook: Boolean = true,

    val autoIso: Boolean = true,
    val iso: Int = 400,
    val shutterNs: Long = 20_000_000,
    /** Keep the shutter at natural motion blur when the frame rate changes. */
    val naturalShutter: Boolean = true,
    val fastShutter: Boolean = true,
    val evThirds: Int = 0,
    val maxAutoIso: Int = 3200,
    val mainsHz: Int = 50,

    val autoWhite: Boolean = true,
    val kelvin: Int = 5600,
    val tint: Int = 0,
    val holdWhite: Boolean = true,

    val autoFocus: Boolean = true,
    val diopters: Float = 1f,
    val zoom: Float = 1f,

    val steadyLens: Boolean = true,
    val steadyElectronic: Boolean = false,
    val sharpen: Boolean = false,
    val cleanNoise: Boolean = true,

    val sound: Boolean = true,
    val micSource: Int = 5,
    val micDevice: Int = 0,
    val gainDb: Int = 0,

    val peaking: Boolean = false,
    val zebra: Boolean = false,
    val falseColor: Boolean = false,
    val scope: Scope = Scope.HISTOGRAM,
    val guide: Guide = Guide.OFF,
    val thirds: Boolean = true,
    val level: Boolean = true,
    val desqueeze: Float = 1f,
) {
    fun save(c: Context) {
        val e = prefs(c).edit()
        for (f in FIELDS) when (val v = f.get(this)) {
            is Boolean -> e.putBoolean(f.name, v)
            is Int -> e.putInt(f.name, v)
            is Long -> e.putLong(f.name, v)
            is Float -> e.putFloat(f.name, v)
            is String -> e.putString(f.name, v)
            is Enum<*> -> e.putString(f.name, v.name)
        }
        e.apply()
    }

    companion object {
        private class Field(val name: String, val get: (Settings) -> Any)

        private val FIELDS = listOf(
            Field("introDone") { it.introDone }, Field("lensKey") { it.lensKey }, Field("res") { it.res }, Field("fps") { it.fps },
            Field("source") { it.source }, Field("codec") { it.codec }, Field("mbps") { it.mbps }, Field("allIntra") { it.allIntra },
            Field("slowTo") { it.slowTo }, Field("lookId") { it.lookId }, Field("bake") { it.bake }, Field("showLook") { it.showLook },
            Field("autoIso") { it.autoIso }, Field("iso") { it.iso }, Field("shutterNs") { it.shutterNs },
            Field("naturalShutter") { it.naturalShutter }, Field("fastShutter") { it.fastShutter }, Field("evThirds") { it.evThirds },
            Field("maxAutoIso") { it.maxAutoIso }, Field("mainsHz") { it.mainsHz }, Field("autoWhite") { it.autoWhite },
            Field("kelvin") { it.kelvin }, Field("tint") { it.tint }, Field("holdWhite") { it.holdWhite }, Field("autoFocus") { it.autoFocus },
            Field("diopters") { it.diopters }, Field("zoom") { it.zoom }, Field("steadyLens") { it.steadyLens },
            Field("steadyElectronic") { it.steadyElectronic }, Field("sharpen") { it.sharpen }, Field("cleanNoise") { it.cleanNoise },
            Field("sound") { it.sound }, Field("micSource") { it.micSource }, Field("micDevice") { it.micDevice }, Field("gainDb") { it.gainDb },
            Field("peaking") { it.peaking }, Field("zebra") { it.zebra }, Field("falseColor") { it.falseColor }, Field("scope") { it.scope },
            Field("guide") { it.guide }, Field("thirds") { it.thirds }, Field("level") { it.level }, Field("desqueeze") { it.desqueeze },
        )

        private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

        fun load(c: Context): Settings {
            val p = prefs(c)
            val d = Settings(mainsHz = mainsFor(c.resources.configuration.locales[0]?.country, java.util.TimeZone.getDefault().id))
            return try {
                Settings(
                    p.getBoolean("introDone", d.introDone), p.getString("lensKey", d.lensKey)!!, pick(p.getString("res", null), d.res),
                    p.getInt("fps", d.fps), pick(p.getString("source", null), d.source), pick(p.getString("codec", null), d.codec),
                    p.getInt("mbps", d.mbps), p.getBoolean("allIntra", d.allIntra), p.getInt("slowTo", d.slowTo),
                    p.getString("lookId", d.lookId)!!, p.getBoolean("bake", d.bake), p.getBoolean("showLook", d.showLook),
                    p.getBoolean("autoIso", d.autoIso), p.getInt("iso", d.iso), p.getLong("shutterNs", d.shutterNs),
                    p.getBoolean("naturalShutter", d.naturalShutter), p.getBoolean("fastShutter", d.fastShutter), p.getInt("evThirds", d.evThirds),
                    p.getInt("maxAutoIso", d.maxAutoIso), p.getInt("mainsHz", d.mainsHz), p.getBoolean("autoWhite", d.autoWhite),
                    p.getInt("kelvin", d.kelvin), p.getInt("tint", d.tint), p.getBoolean("holdWhite", d.holdWhite),
                    p.getBoolean("autoFocus", d.autoFocus), p.getFloat("diopters", d.diopters), p.getFloat("zoom", d.zoom),
                    p.getBoolean("steadyLens", d.steadyLens), p.getBoolean("steadyElectronic", d.steadyElectronic),
                    p.getBoolean("sharpen", d.sharpen), p.getBoolean("cleanNoise", d.cleanNoise), p.getBoolean("sound", d.sound),
                    p.getInt("micSource", d.micSource), p.getInt("micDevice", d.micDevice), p.getInt("gainDb", d.gainDb),
                    p.getBoolean("peaking", d.peaking), p.getBoolean("zebra", d.zebra), p.getBoolean("falseColor", d.falseColor),
                    pick(p.getString("scope", null), d.scope), pick(p.getString("guide", null), d.guide), p.getBoolean("thirds", d.thirds),
                    p.getBoolean("level", d.level), p.getFloat("desqueeze", d.desqueeze),
                )
            } catch (e: ClassCastException) { d }
        }

        private inline fun <reified T : Enum<T>> pick(name: String?, default: T): T = enumValues<T>().firstOrNull { it.name == name } ?: default

        /** Lights pulse at 60 Hz in most of the Americas and a few other places, 50 Hz elsewhere. */
        internal fun mainsFor(country: String?, zone: String): Int {
            // The clock says where the phone is. The language setting often names another country.
            if (zone.startsWith("America/")) return if (zone.contains("Argentina") || zone.endsWith("Santiago") || zone.endsWith("Montevideo") || zone.endsWith("Asuncion") || zone.endsWith("La_Paz")) 50 else 60
            if (zone in setOf("Asia/Seoul", "Asia/Taipei", "Asia/Manila", "Asia/Riyadh", "Pacific/Honolulu")) return 60
            if (zone.contains('/') && !zone.startsWith("Etc/")) return 50
            return if (country in setOf("US", "CA", "MX", "BR", "KR", "TW", "PH", "SA", "CO")) 60 else 50
        }
    }
}
