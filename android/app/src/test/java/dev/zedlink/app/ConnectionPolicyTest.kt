package dev.zedlink.app

import org.junit.Assert.*
import org.junit.Test

class ConnectionPolicyTest {
    private val gateway = java.util.UUID.nameUUIDFromBytes("zedlink-pairing-fixture".toByteArray()).toString()
    private fun rejects(value: String) {
        try { ConnectionLinks.parse(value); fail("Unsafe pairing link accepted") } catch (_: IllegalArgumentException) { }
    }
    @Test fun loadsPairingAndAlreadyPairedLinksWithoutLosingIdentity() {
        val (profile, code) = ConnectionLinks.parse("https://desktop.example:44679/#v=1&gateway=$gateway&pair=0123456789")
        assertEquals("https://desktop.example:44679", profile.endpoint)
        assertEquals(gateway, profile.gatewayId)
        assertEquals("0123456789", code)
        assertNull(ConnectionLinks.parse("https://[fd00::1]/#gateway=$gateway").second)
    }
    @Test fun rejectsCredentialInjectionAndAmbiguousLinkFields() {
        listOf("http://desktop/#gateway=$gateway", "https://user:secret@desktop/#gateway=$gateway",
            "https://desktop/?token=secret#gateway=$gateway", "https://desktop/prefix#gateway=$gateway",
            "https://desktop/#gateway=$gateway&gateway=$gateway", "https://desktop/#gateway=$gateway&extra=value",
            "https://desktop/#v=2&gateway=$gateway&pair=0123456789", "https://desktop/#v=1&gateway=$gateway&pair=٠١٢٣٤٥٦٧٨٩",
            "https://desktop/#gateway=1-1-1-1-1", "https://desktop:0/#gateway=$gateway").forEach(::rejects)
    }
    @Test fun appLinksRequireAnExplicitVerifiedHttpsDestination() {
        val (profile, code) = ConnectionLinks.parse("zedlink://pair?endpoint=https%3A%2F%2Fdesktop.example%3A44679&v=1&gateway=$gateway&pair=0123456789")
        assertEquals("https://desktop.example:44679", profile.endpoint)
        assertEquals("0123456789", code)
        listOf("zedlink://pair?endpoint=http%3A%2F%2Fdesktop&gateway=$gateway",
            "zedlink://notification?endpoint=https%3A%2F%2Fdesktop&gateway=$gateway",
            "zedlink://pair/path?endpoint=https%3A%2F%2Fdesktop&gateway=$gateway",
            "zedlink://pair?endpoint=https%3A%2F%2Fdesktop&gateway=$gateway&endpoint=https%3A%2F%2Fother",
            "zedlink://pair?endpoint=https%3A%2F%2Fdesktop&gateway=$gateway&secret=anything").forEach(::rejects)
    }
    @Test fun differentRoutesKeepTheirIdentityAndEditsReuseTheSavedIdentity() {
        val first = ConnectionProfile("Tailnet", "https://desktop.example", gateway, "first", "Tailscale")
        val second = ConnectionProfile("LAN", "https://desktop.lan", gateway, "second", "Local HTTPS")
        assertEquals("second", ConnectionProfiles.profileForSave(second, listOf(first)).id)
        assertEquals("first", ConnectionProfiles.profileForSave(first.copy(endpoint = "https://new.example"), listOf(first, second)).id)
        assertEquals("first", ConnectionProfiles.profileForSave(first.copy(id = "fresh", endpoint = first.endpoint + "/"), listOf(first, second)).id)
    }
    @Test fun draftKeysKeepGatewayAndWorkspaceBoundaries() {
        assertEquals(draftStorageKey("GATEWAY", "workspace", "thread"), draftStorageKey("gateway", "workspace", "thread"))
        assertNotEquals(draftStorageKey("gateway", "first", "thread"), draftStorageKey("gateway", "second", "thread"))
        assertNotEquals(draftStorageKey("first", "workspace", "thread"), draftStorageKey("second", "workspace", "thread"))
        assertNotEquals(draftStorageKey("gateway", "a:b", "c"), draftStorageKey("gateway", "a", "b:c"))
        assertNull(draftStorageKey("gateway", null, "thread"))
    }
    @Test fun networkFailuresDoNotClaimTheVpnIsDisabledOrZedIsDown() {
        assertTrue(connectionFailure(java.net.UnknownHostException()).contains("Hostname lookup"))
        assertTrue(connectionFailure(javax.net.ssl.SSLException("fixture")).contains("identity"))
        assertFalse(connectionFailure(java.net.SocketTimeoutException()).contains("pairing result"))
    }
    @Test fun discoveryTimeoutNeverClaimsPairingWasSubmitted() {
        for (phase in listOf("connect", "response")) {
            val message = connectionFailure(GatewayTimeoutException("discovery", phase, false))
            assertTrue(message.contains("HTTPS gateway check"))
            assertTrue(message.contains("No pairing request was sent"))
            assertFalse(message.contains("unknown"))
        }
    }
    @Test fun pairingTimeoutDistinguishesConnectFailureFromUnknownSubmission() {
        assertTrue(connectionFailure(GatewayTimeoutException("pairing", "connect", false)).contains("No pairing request was sent"))
        val submitted = connectionFailure(GatewayTimeoutException("pairing", "response", true))
        assertTrue(submitted.contains("unknown"))
        assertTrue(submitted.contains("Do not retry automatically"))
        assertFalse(submitted.contains("No pairing request was sent"))
    }

    @Test fun phoneInviteCarriesNameAndMeshAndMatchesIosFormat() {
        val source = ConnectionProfile("Ноутбук & дом=1", "https://192.168.1.5:8443", gateway, meshEndpoint = "https://[201:abcd::1]:8443")
        val link = ConnectionLinks.invite(source, "9876543210")
        assertTrue(link.startsWith("https://192.168.1.5:8443/#v=1&gateway=$gateway&pair=9876543210&name="))
        val (profile, code) = ConnectionLinks.parse(link)
        assertEquals("9876543210", code)
        assertEquals("Ноутбук & дом=1", profile.name)
        assertEquals("https://192.168.1.5:8443", profile.endpoint)
        assertEquals("https://[201:abcd::1]:8443", profile.meshEndpoint)
        assertEquals(gateway, profile.gatewayId)
        // The iOS app's invite (same encoding) parses the same way.
        val ios = "https://192.168.1.5:8443/#v=1&gateway=$gateway&pair=9876543210&name=%D0%9D%D0%BE%D1%83%D1%82%D0%B1%D1%83%D0%BA&mesh=https%3A%2F%2F%5B201%3Aabcd%3A%3A1%5D%3A8443"
        assertEquals("Ноутбук", ConnectionLinks.parse(ios).first.name)
    }
    @Test fun phoneInviteRejectsInsecureMeshAndUnknownFields() {
        rejects("https://desk:8443/#v=1&gateway=$gateway&pair=0123456789&mesh=http%3A%2F%2Fevil")
        rejects("https://desk:8443/#v=1&gateway=$gateway&pair=0123456789&token=abc")
        rejects("https://desk:8443/#gateway=$gateway&name=x")
    }
    @Test fun inviteBundleRoundTripsSeveralGateways() {
        val other = "0f1e2d3c-4b5a-4968-8776-655443322110"
        val gateways = listOf(
            InviteBundles.Gateway(gateway, "0123456789", listOf(
                InviteBundles.Connection("Дом", "https://192.168.1.5:8443", "https://[201:abcd::1]:8443"),
                InviteBundles.Connection("Tailscale", "https://desk.example.ts.net:8443"))),
            InviteBundles.Gateway(other, "9876543210", listOf(InviteBundles.Connection("Сервер", "https://10.0.0.2:8443"))))
        val link = InviteBundles.link(gateways)
        assertTrue(link.startsWith(InviteBundles.Prefix))
        assertEquals(gateways, InviteBundles.parse(link))
        assertTrue(ConnectionLinks.looksLikePairing(link))
        val saved = InviteBundles.profiles(gateways[0])
        assertEquals(listOf("https://192.168.1.5:8443", "https://desk.example.ts.net:8443"), saved.map { it.endpoint })
        assertEquals("https://[201:abcd::1]:8443", saved[0].meshEndpoint)
        // What the iOS app encodes (sorted keys, unescaped slashes) parses the same way.
        val ios = "zedlink://invite?d=eyJnIjpbeyJjIjpbeyJlIjoiaHR0cHM6Ly8xOTIuMTY4LjEuNTo4NDQzIiwibSI6Imh0dHBzOi8vWzIwMTphYmNkOjoxXTo4NDQzIiwibiI6ItCU0L7QvCJ9LHsiZSI6Imh0dHBzOi8vZGVzay5leGFtcGxlLnRzLm5ldDo4NDQzIiwibiI6IlRhaWxzY2FsZSJ9XSwiY29kZSI6IjAxMjM0NTY3ODkiLCJpZCI6ImEzYTMzOGI5LTliNmItNGUwNy05YzFhLWNhNmI4OGE0ZTVkOSJ9XSwidiI6MX0"
        assertEquals(gateways.take(1).map { it.copy(id = "a3a338b9-9b6b-4e07-9c1a-ca6b88a4e5d9") }, InviteBundles.parse(ios))
    }
    @Test fun inviteBundleRejectsBadCodesAddressesAndDuplicates() {
        fun link(json: String) = InviteBundles.Prefix + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val ok = """{"v":1,"g":[{"id":"$gateway","code":"0123456789","c":[{"n":"A","e":"https://a:1"}]}]}"""
        assertNotNull(InviteBundles.parse(link(ok)))
        assertNull(InviteBundles.parse(link(ok.replace("0123456789", "012345678"))))
        assertNull(InviteBundles.parse(link(ok.replace("https://a:1", "http://a:1"))))
        assertNull(InviteBundles.parse(link(ok.replace("\"v\":1", "\"v\":2"))))
        val entry = """{"id":"$gateway","code":"0123456789","c":[{"n":"A","e":"https://a:1"}]}"""
        assertNull(InviteBundles.parse(link("""{"v":1,"g":[$entry,$entry]}""")))
        assertNull(InviteBundles.parse(InviteBundles.Prefix + "not*base64"))
    }
}
