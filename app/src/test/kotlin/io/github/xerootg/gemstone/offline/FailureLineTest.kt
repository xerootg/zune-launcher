package io.github.xerootg.gemstone.offline

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import io.github.xerootg.gemstone.net.NoInternet
import io.github.xerootg.gemstone.net.NoNetwork
import io.github.xerootg.gemstone.net.OFFLINE
import io.github.xerootg.gemstone.net.UNREACHABLE
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

/** What a download's row says when it did not finish, as the player hands over the failure. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FailureLineTest {
    // [cause] as the player wraps a failure of the request it made.
    private fun wrapped(cause: IOException) = HttpDataSource.HttpDataSourceException(
        cause,
        DataSpec(Uri.parse("https://music.example/file")),
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
    )

    @Test
    fun aRequestTheGateHeldBackIsThePhoneOfflineNotTheServer() {
        assertEquals(OFFLINE, OfflineRules.failureLine(wrapped(NoNetwork())))
        assertEquals(OFFLINE, OfflineRules.failureLine(wrapped(NoInternet())))
    }

    @Test
    fun aServerThatDidNotAnswerIsStillUnreachable() {
        assertEquals(UNREACHABLE, OfflineRules.failureLine(wrapped(ConnectException("refused"))))
    }

    @Test
    fun aCertificateThePhoneWillNotTakeIsNamedAsSuch() {
        val untrusted = SSLHandshakeException("not trusted").apply { initCause(CertificateException("unknown issuer")) }
        assertEquals("the server's certificate is not trusted by this phone", OfflineRules.failureLine(wrapped(untrusted)))
    }
}
