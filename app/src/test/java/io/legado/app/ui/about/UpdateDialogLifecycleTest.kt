package io.legado.app.ui.about

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateDialogLifecycleTest {

    @Test
    fun `startup does not check for upstream app updates`() {
        val main = projectFile("src/main/java/io/legado/app/ui/main/MainActivity.kt").readText()
        val settings = projectFile("src/main/res/xml/pref_config_other.xml").readText()

        assertFalse(main.contains("AppUpdate"))
        assertFalse(settings.contains("autoUpdateVariant"))
    }

    @Test
    fun `about opens personal releases without an upstream update check`() {
        val about = projectFile("src/main/java/io/legado/app/ui/about/AboutFragment.kt").readText()
        val preferences = projectFile("src/main/res/xml/about.xml").readText()
        assertTrue(about.contains("\"personal_releases\" -> openUrl(R.string.personal_releases_url)"))
        assertTrue(preferences.contains("\"personal_releases\""))
        assertFalse(preferences.contains("\"check_beta_update\""))
        assertFalse(about.contains("AppUpdate"))
        assertTrue(projectFile("src/main/res/values/strings.xml").readText()
            .contains("https://github.com/CATMIAOZHI/legado/releases</string>"))
    }

    @Test
    fun `update dialog carries release metadata into the toolbar`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/about/UpdateDialog.kt"
        ).readText()

        assertTrue(source.contains("putLong(\"size\", updateInfo.size)"))
        assertTrue(source.contains("putLong(\"createdAt\", updateInfo.createdAt)"))
        assertTrue(source.contains("ConvertUtils.formatFileSize(size)"))
        assertTrue(source.contains("DateTimeFormatter.ISO_LOCAL_DATE"))
    }

    @Test
    fun `update dialog keeps beta browser and formal download actions distinct`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/about/UpdateDialog.kt"
        ).readText()

        assertTrue(source.contains("putBoolean(\"isBeta\", updateInfo.isBeta)"))
        assertTrue(source.contains("binding.betaActions.isVisible = true"))
        assertTrue(source.contains("setLayout(0.9f, 0.8f)"))
        assertTrue(source.contains("if (isBetaUpdate) R.string.beta_update_now else R.string.action_download"))
        assertTrue(source.contains("url?.takeIf(String::isNotBlank)?.let { requireContext().openUrl(it) }"))
        assertTrue(source.contains("startDownload(url)"))
    }

    @Test
    fun `formal update hides only the primary toolbar download action`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/about/UpdateDialog.kt"
        ).readText()

        assertTrue(source.contains("binding.toolBar.menu.findItem(R.id.menu_download).isVisible = false"))
        assertTrue(source.contains("R.id.menu_download_backup).isVisible"))
        assertTrue(source.contains("R.id.menu_download_mirror).isVisible"))
        assertTrue(source.contains("R.id.menu_download_alternate_mirror).isVisible"))
    }

    @Test
    fun `formal update dialog exposes the backup cdn separately from github`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/about/UpdateDialog.kt"
        ).readText()

        assertTrue(source.contains("putString(\"mirrorUrl\", updateInfo.mirrorDownloadUrl)"))
        assertTrue(
            source.contains(
                "putString(\"alternateMirrorUrl\", updateInfo.alternateMirrorDownloadUrl)"
            )
        )
        assertTrue(source.contains("R.id.menu_download_mirror).isVisible"))
        assertTrue(
            source.contains(
                "R.id.menu_download_mirror -> startDownload(arguments?.getString(\"mirrorUrl\"))"
            )
        )
        assertTrue(source.contains("R.id.menu_download_alternate_mirror).isVisible"))
        assertTrue(
            source.contains(
                "R.id.menu_download_alternate_mirror ->"
            ) && source.contains("startDownload(arguments?.getString(\"alternateMirrorUrl\"))")
        )
        assertTrue(source.contains("R.id.menu_download_backup -> startDownload"))
        assertTrue(
            projectFile("src/main/res/menu/app_update.xml")
                .readText()
                .contains("android:id=\"@+id/menu_download_mirror\"")
        )
        assertTrue(
            projectFile("src/main/res/menu/app_update.xml")
                .readText()
                .contains("android:id=\"@+id/menu_download_alternate_mirror\"")
        )
    }

    private fun projectFile(pathInApp: String): File {
        return sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?: error("Project file not found: $pathInApp")
    }
}
