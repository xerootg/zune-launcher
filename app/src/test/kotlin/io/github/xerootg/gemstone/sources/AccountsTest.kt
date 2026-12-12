package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.NoNetwork
import io.github.xerootg.gemstone.net.classify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class AccountsTest {
    private class MapValues : KeyValues {
        val map = HashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    /** Stands in for the key store: reversible, and visibly not the plain text. */
    private class FakeBox : SecretBox {
        override fun seal(plain: String) = "sealed:" + plain.reversed()
        override fun open(sealed: String) = sealed.removePrefix("sealed:").takeIf { it != sealed }?.reversed()
    }

    private val account = Account("subsonic-1", Account.SUBSONIC, "https://music.example.org/", "owner", "navidrome")

    @Test
    fun secretsAreOnlyKeptSealed() {
        val values = MapValues()
        val store = AccountStore(values, FakeBox())
        store.save(account, "the token")
        assertEquals(listOf(account), store.accounts.value)
        assertEquals("the token", store.secret("subsonic-1"))
        assertTrue(values.map.values.none { it.contains("the token") })
        // A second store reads the same accounts back.
        assertEquals(listOf(account), AccountStore(values, FakeBox()).accounts.value)
    }

    @Test
    fun savingAgainReplacesAndRemovingForgets() {
        val values = MapValues()
        val store = AccountStore(values, FakeBox())
        store.save(account, "one")
        store.save(account.copy(label = "home"), "two")
        assertEquals(listOf("home"), store.accounts.value.map { it.label })
        assertEquals("two", store.secret("subsonic-1"))
        store.remove("subsonic-1")
        assertTrue(store.accounts.value.isEmpty())
        assertNull(store.secret("subsonic-1"))
        assertFalse(values.map.keys.any { it.startsWith("secret:") })
    }

    @Test
    fun unreadableSecretIsNoSecret() {
        val values = MapValues()
        val store = AccountStore(values, FakeBox())
        store.save(account, "x")
        values.map["secret:subsonic-1"] = "garbage"
        assertNull(store.secret("subsonic-1"))
    }

    @Test
    fun summarySaysWhoWhereAndAnyTrouble() {
        assertEquals("owner · music.example.org", account.summary(null))
        assertEquals("owner · music.example.org · " + troubleLine(SourceTrouble.Unreachable), account.summary(SourceTrouble.Unreachable))
        assertEquals("music.example.org", account.copy(user = "").summary(null))
    }

    @Test
    fun newIdsHaveNoColons() {
        val id = Sources.newId(Account.SUBSONIC)
        assertTrue(id.startsWith("subsonic-"))
        assertFalse(':' in id)
    }

    @Test
    fun failuresBecomeTroubles() {
        assertEquals(SourceTrouble.Untrusted, classify(SSLPeerUnverifiedException("name")))
        assertEquals(SourceTrouble.Untrusted, classify(SSLHandshakeException("x").apply { initCause(CertificateException("self-signed")) }))
        assertEquals(SourceTrouble.Unreachable, classify(SSLHandshakeException("not tls")))
        assertEquals(SourceTrouble.Unreachable, classify(IOException("timeout")))
        assertEquals(SourceTrouble.Failed, classify(IllegalStateException()))
        // Held back for want of a network: offline, no fault of the server, for every feature alike.
        assertEquals(SourceTrouble.Offline, classify(NoNetwork()))
        assertEquals(SourceTrouble.Unreachable, classify(IOException("refused")))
    }

    @Test
    fun resealingChangesOnlyTheSecretOfAnAccountStillThere() {
        val values = MapValues()
        val store = AccountStore(values, FakeBox())
        store.save(account, "first")
        val list = store.accounts.value
        store.reseal(account.id, "first", "second")
        assertEquals("second", store.secret(account.id))
        // The list is the very same, so nothing that follows it is told of a change.
        assertTrue(list === store.accounts.value)
        store.remove(account.id)
        store.reseal(account.id, "second", "third")
        assertEquals(null, store.secret(account.id))
    }

    @Test
    fun aRenewalFromAReplacedSignInLeavesTheNewOneAlone() {
        val store = AccountStore(MapValues(), FakeBox())
        store.save(account, "old pair")
        store.save(account, "fresh sign-in")
        store.reseal(account.id, "old pair", "old pair renewed")
        assertEquals("fresh sign-in", store.secret(account.id))
    }
}
