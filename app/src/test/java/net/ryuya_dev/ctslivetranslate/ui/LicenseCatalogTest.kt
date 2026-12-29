package net.ryuya_dev.ctslivetranslate.ui

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseCatalogTest {
    private val assets = File("src/main/assets")

    @Test
    fun catalogReferencesExactlyTheBundledFiles() {
        val paths = LicenseEntry.entries.map { it.license.assetPath }.toSet()
        val files = assets.resolve("legal").walkTopDown().filter { it.isFile }
            .map { it.relativeTo(assets).invariantSeparatorsPath }.toSet()
        assertEquals(paths, files)
        for (entry in LicenseEntry.entries) {
            val file = assets.resolve(entry.license.assetPath)
            assertTrue(entry.name, file.isFile && file.length() > 0)
        }
    }

    @Test
    fun componentsUseTheirOwnLicenseTexts() {
        for (entry in LicenseEntry.entries) {
            val expected = when (entry) {
                LicenseEntry.PROJECT -> "legal/PROJECT-MIT.txt"
                LicenseEntry.RUNTIME_KIT -> "legal/XPOSED-RUNTIME-KIT-MIT.txt"
                LicenseEntry.KOTLIN -> "legal/KOTLIN-2.5.0.txt"
                else -> "legal/APACHE-2.0.txt"
            }
            assertEquals(entry.name, expected, entry.license.assetPath)
        }
    }

    @Test
    fun onlyReviewedFilesAreBundledWithoutGplOrLgpl() {
        // 許可リストと原本のハッシュで、不要なファイルの追加や本文の途中欠落も検出する。
        val expected = mapOf(
            "APACHE-2.0.txt" to "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
            "KOTLIN-2.5.0.txt" to "a6927dcb7f5e8fc82bae9c40a30d5b273b11ab1ea1c57281d99c83ce1c4c7c89",
            "PROJECT-MIT.txt" to "bfc5ed32fd0047fedbc45c56cdd940ea9c4175ce405deabb5793bd17ecf5e57a",
            "XPOSED-RUNTIME-KIT-MIT.txt" to "a7f6ff4d3a3e4145b02457b7ad2cddc8d4b7c63a45914f6a85d39bb4b34a8fe5",
        )
        val legal = assets.resolve("legal")
        val actual = legal.walkTopDown().filter { it.isFile }.associate { file ->
            file.relativeTo(legal).invariantSeparatorsPath to
                MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        }
        assertEquals(expected, actual)
    }

    @Test
    fun apacheAndKotlinIncludeFullTermsAndThirdPartyNotices() {
        val apache = assets.resolve(LicenseText.APACHE.assetPath).readText()
        assertTrue(apache.contains("Version 2.0, January 2004"))
        assertTrue(apache.contains("END OF TERMS AND CONDITIONS"))
        assertTrue(apache.contains("APPENDIX: How to apply the Apache License to your work."))
        val kotlin = assets.resolve(LicenseText.KOTLIN.assetPath).readText()
        assertTrue(kotlin.contains("Kotlin standard library 2.5.0"))
        assertTrue(kotlin.contains("third_party/threetenbp_license.txt"))
        assertTrue(kotlin.contains("Boost Software License - Version 1.0"))
    }

    @Test
    fun mitTextsPreserveBothCopyrightNotices() {
        val project = assets.resolve(LicenseText.PROJECT.assetPath)
        val kit = assets.resolve(LicenseText.RUNTIME_KIT.assetPath)
        assertArrayEquals(File("../LICENSE").readBytes(), project.readBytes())
        assertTrue("Copyright (c) 2026 ryuya" in project.readLines())
        assertTrue("Copyright (c) 2026 ryuya0124" in kit.readLines())
        for (file in listOf(project, kit)) {
            val text = file.readText()
            assertTrue(text.contains("Permission is hereby granted, free of charge"))
            assertTrue(text.contains("THE SOFTWARE IS PROVIDED \"AS IS\""))
        }
    }
}
