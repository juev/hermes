package org.evsyukov.hermes.ui.settings

import android.content.Context
import com.mikepenz.aboutlibraries.Libs
import com.mikepenz.aboutlibraries.util.withJson
import org.evsyukov.hermes.R

/** A license as the screen shows it: its short name and the full text. */
data class LicenseText(val name: String, val text: String)

/** Something the APK is built from, with the licenses it comes under. */
data class Component(val name: String, val version: String, val licenses: List<LicenseText>)

data class Licenses(val app: LicenseText, val libraries: List<Component>)

/** Reads the texts the build put into the APK; runs off the main thread. */
fun loadLicenses(context: Context): Licenses {
    val assets = context.assets
    val app = assets.open("legal/LICENSE").bufferedReader().use { it.readText() }
    val libraries = Libs.Builder().withJson(context, R.raw.aboutlibraries).build().libraries.map { library ->
        Component(
            library.name,
            library.artifactVersion.orEmpty(),
            library.licenses.map { LicenseText(it.spdxId ?: it.name, it.licenseContent ?: it.url.orEmpty()) },
        )
    }.sortedBy { it.name.lowercase() }
    return Licenses(LicenseText("MIT", app), libraries)
}
