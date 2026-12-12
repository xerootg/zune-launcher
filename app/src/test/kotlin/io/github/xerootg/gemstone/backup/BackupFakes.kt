package io.github.xerootg.gemstone.backup

import io.github.xerootg.gemstone.data.StoredFiles
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.SecretBox
import io.github.xerootg.gemstone.sources.feeds.Blobs
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** A preference file in memory, typed as the phone's are; the stores read and write its strings. */
class MapFile : SettingFile, KeyValues {
    val map = mutableMapOf<String, Any>()

    override fun read(): Map<String, *> = map.toMap()

    override fun replace(values: Map<String, Any>) {
        map.clear()
        map.putAll(values)
    }

    override fun get(key: String) = map[key] as? String

    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

class MapBlobs : Blobs {
    val map = mutableMapOf<String, String>()

    override fun read(name: String) = map[name]

    override fun has(name: String) = name in map

    override fun names(): List<String> = map.keys.toList()

    override fun write(name: String, text: String?) {
        if (text == null) map.remove(name) else map[name] = text
    }
}

/** A key store's seal: AES-GCM under a key of this install's own, which no other install can open. */
class InstallBox : SecretBox {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun seal(plain: String): String {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce)) }
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(plain.toByteArray()))
    }

    override fun open(sealed: String): String? = try {
        val bytes = Base64.getDecoder().decode(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12)) }
        String(cipher.doFinal(bytes, 12, bytes.size - 12))
    } catch (_: Exception) {
        null
    }
}

/**
 * One install of the launcher under [packageName]: its own preference files, whole files, key
 * store and import waiting, as the phone keeps them apart for each application id.
 */
class Install(val packageName: String) {
    val box = InstallBox()
    val files = SettingAreas.associate { it.file to MapFile() }

    /** The mail apps' ids, in a file of their own that no area names. */
    val mailIds = MapFile()
    val blobs = FileAreas.all.associateWith { MapBlobs() }
    val staged = MapBlobs()
    val texts = blobs.mapValues { (_, blobs) -> TextFile(blobs, FILE) }
    val backup = SettingsBackup(files, texts, box, staged)

    fun file(name: String) = files.getValue(name)
    val settings get() = file(StoredFiles.SETTINGS)
    val signIns get() = file(StoredFiles.SIGN_INS)
    fun text(area: String) = blobs.getValue(area).map[FILE]
    fun setText(area: String, text: String?) = blobs.getValue(area).write(FILE, text)

    /** Everything this install keeps, to see that something changed nothing. */
    fun everything(): Any = listOf(files.mapValues { it.value.map.toMap() }, blobs.mapValues { it.value.map.toMap() }, staged.map.toMap())

    private companion object {
        const val FILE = "file.json"
    }
}

/** Light enough for tests to run quickly; the format's own default is tested once on its own. */
val FastKdf = KdfParams(memoryKiB = 8 * 1024, iterations = 1, parallelism = 1)
