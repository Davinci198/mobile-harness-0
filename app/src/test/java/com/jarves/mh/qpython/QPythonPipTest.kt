package com.jarves.mh.qpython

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QPythonPipTest {
    @Test
    fun `requirement validation accepts specs and rejects options and shell text`() {
        listOf("requests", "numpy==2.1.*", "uvicorn[standard]>=0.30", "requests>=2,<3").forEach {
            assertTrue("expected valid: $it", QPythonPip.isValidRequirement(it))
        }
        listOf("", "foo bar", "-e .", "--upgrade", "foo\nbar", "foo; rm", "foo/bar", "@url").forEach {
            assertFalse("expected invalid: $it", QPythonPip.isValidRequirement(it))
        }
    }

    @Test
    fun `package name validation accepts names and rejects traversal`() {
        listOf("six", "typing_extensions", "pip").forEach {
            assertTrue(QPythonPip.isValidPackageName(it))
        }
        listOf("-x", "a b", "../x", "").forEach {
            assertFalse(QPythonPip.isValidPackageName(it))
        }
    }

    @Test
    fun `command builders produce exact argv lists`() {
        assertEquals(
            listOf("python3", "-m", "pip", "install", "--upgrade", "requests>=2"),
            QPythonPip.installCommand(" requests>=2 "),
        )
        assertEquals(
            listOf("python3", "-m", "pip", "uninstall", "-y", "six"),
            QPythonPip.uninstallCommand("six"),
        )
        assertEquals(
            listOf("python3", "-m", "pip", "install", "--upgrade", "pip"),
            QPythonPip.upgradePipCommand(),
        )
        assertEquals(
            listOf("python3", "-m", "pip", "list", "--format=json"),
            QPythonPip.listAllCommand(),
        )
        assertEquals(
            listOf("python3", "-m", "pip", "list", "--user", "--format=json"),
            QPythonPip.listUserCommand(),
        )
    }

    @Test
    fun `parsePackageList parses valid json and fails malformed`() {
        val parsed = QPythonPip.parsePackageList(
            """[{"name":"six","version":"1.16.0"},{"name":"pip","version":"24.0"}]""",
        ).getOrThrow()
        assertEquals(
            listOf(QPythonPackage("six", "1.16.0"), QPythonPackage("pip", "24.0")),
            parsed,
        )
        assertTrue(QPythonPip.parsePackageList("not json").isFailure)
        assertTrue(QPythonPip.parsePackageList("{}").isFailure)
    }

    @Test
    fun `mergePackages marks user site packages and sorts`() {
        val merged = QPythonPip.mergePackages(
            all = listOf(QPythonPackage("pip", "24.0"), QPythonPackage("six", "1.16.0")),
            user = listOf(QPythonPackage("six", "1.16.0")),
        )
        assertEquals(
            listOf(
                QPythonInstalledPackage("pip", "24.0", false),
                QPythonInstalledPackage("six", "1.16.0", true),
            ),
            merged,
        )

        val normalized = QPythonPip.mergePackages(
            all = listOf(QPythonPackage("typing_extensions", "4.12.0")),
            user = listOf(QPythonPackage("typing-extensions", "4.12.0")),
        )
        assertEquals(listOf(QPythonInstalledPackage("typing_extensions", "4.12.0", true)), normalized)
    }

    @Test
    fun `isUninstallAllowed only accepts user packages`() {
        val packages = listOf(
            QPythonInstalledPackage("six", "1.16.0", true),
            QPythonInstalledPackage("pip", "24.0", false),
        )
        assertTrue(QPythonPip.isUninstallAllowed("six", packages))
        assertTrue(QPythonPip.isUninstallAllowed("SIX", packages))
        assertFalse(QPythonPip.isUninstallAllowed("pip", packages))
        assertFalse(QPythonPip.isUninstallAllowed("unknown", packages))
    }

    @Test
    fun `isUserPackage checks the fresh user list`() {
        val user = listOf(QPythonPackage("six", "1.16.0"), QPythonPackage("typing_extensions", "4.12.0"))
        assertTrue(QPythonPip.isUserPackage("six", user))
        assertTrue(QPythonPip.isUserPackage("typing-extensions", user))
        assertFalse(QPythonPip.isUserPackage("pip", user))
    }
}
