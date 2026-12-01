// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Contract for `res/xml/network_security_config.xml` (regression for fixed defect #7,
 * audit SEC-10): HTTPS only, with cleartext allowed for the three loopback/emulator hosts.
 */
class NetworkPolicyTest {

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun config(): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(mainFile("res/xml/network_security_config.xml"))
    }

    private fun Element.childElements(tag: String): List<Element> {
        val nodes = childNodes
        val result = mutableListOf<Element>()
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.nodeType == Node.ELEMENT_NODE && (node as Element).tagName == tag) result.add(node)
        }
        return result
    }

    private fun Element.attr(name: String): String? =
        getAttribute(name).takeIf { it.isNotEmpty() }

    @Test
    fun `base config denies cleartext`() {
        val doc = config()
        assertEquals("network-security-config", doc.documentElement.tagName)
        val base = doc.documentElement.childElements("base-config")
        assertEquals("exactly one base-config", 1, base.size)
        assertEquals("false", base.single().attr("cleartextTrafficPermitted"))
    }

    @Test
    fun `only the three loopback domains allow cleartext`() {
        val doc = config()
        val domainConfigs = doc.documentElement.childElements("domain-config")
        assertEquals("exactly one domain-config", 1, domainConfigs.size)
        val domainConfig = domainConfigs.single()
        assertEquals("true", domainConfig.attr("cleartextTrafficPermitted"))

        val domains = domainConfig.childElements("domain")
        val hosts = domains.map { it.textContent.trim() }.toSet()
        assertEquals(setOf("10.0.2.2", "localhost", "127.0.0.1"), hosts)
        for (domain in domains) {
            assertEquals(
                "includeSubdomains must be false for ${domain.textContent.trim()}",
                "false",
                domain.attr("includeSubdomains"),
            )
        }
    }

    @Test
    fun `no debug overrides weaken the policy`() {
        val doc = config()
        assertEquals(0, doc.getElementsByTagName("debug-overrides").length)
    }

    @Test
    fun `no trust anchors or certificates override the platform trust store`() {
        val doc = config()
        assertEquals(0, doc.getElementsByTagName("trust-anchors").length)
        assertEquals(0, doc.getElementsByTagName("certificates").length)
    }

    @Test
    fun `no public host is exempted from TLS`() {
        val doc = config()
        val nodes = doc.getElementsByTagName("domain")
        val hosts = (0 until nodes.length).map { nodes.item(it).textContent.trim() }
        for (host in hosts) {
            assertTrue("public host exempted from TLS: $host", host in setOf("10.0.2.2", "localhost", "127.0.0.1"))
        }
    }
}


