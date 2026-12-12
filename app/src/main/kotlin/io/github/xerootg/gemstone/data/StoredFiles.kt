package io.github.xerootg.gemstone.data

/**
 * The names of the preference files the launcher keeps, in one place, so the settings export
 * and the parts that write them always mean the same files.
 */
object StoredFiles {
    /**
     * Home, the look, apps' names and hiding, pins, places and the other small settings. The name
     * is from before the project was renamed and stays: an export carries each file under its
     * name, so a new one would leave these settings behind when an older export is imported.
     */
    const val SETTINGS = "zune"

    /** Server sign-ins, automation, and the YouTube Music session: everything sealed with the key store, and the plain parts beside them. */
    const val SIGN_INS = "sources"

    /** What scrobbling reports; its account sits with the sign-ins. */
    const val SCROBBLING = "scrobbling"

    /** Offline listening's cache size and network choice. */
    const val OFFLINE = "offline"

    /** Ratings of the phone's own songs. */
    const val RATINGS = "ratings"

    /** The ids the mail apps gave their accounts; they name the apps as set up on this phone alone. */
    const val MAIL_IDS = "mail_ids"

    /** Earbuds' keys and the settings last sent to them, sealed. */
    const val EARBUDS_KEYS = "earbuds_keys"

    /**
     * How the owner last answered each permission question. It holds for this install alone, as
     * the permissions themselves do, so it is left out of backups and the settings export: a
     * refusal restored onto another phone would send the first tap to system settings.
     */
    const val PERMISSION_ANSWERS = "permission_answers"

    /** When the launcher's own release was last asked about; asked again whenever it is missing. */
    const val UPDATES = "updates"

    /** The folder in the app's files of the podcast subscriptions and places; the episode lists have one of the same name outside backups. */
    const val FEEDS_DIR = "feeds"

    /** The folder outside backups of the listens waiting to be reported. */
    const val LISTENS_DIR = "scrobbling"

    /** The folder outside backups of the list of what is kept offline. */
    const val KEPT_DIR = "offline"

    /** The folder outside backups and the settings export of the Google Keep notes last read. */
    const val KEEP_NOTES_DIR = "keep"

    /** The folder outside backups and the settings export of the Vikunja tasks last read. */
    const val VIKUNJA_DIR = "vikunja"

    /**
     * The folder outside backups and the settings export of the changes made while their server
     * could not be reached (ratings, ticks, new tasks, places in books), each waiting to be sent
     * once the network or the server is back.
     */
    const val WAITING_DIR = "waiting"

    /**
     * The folder outside backups and the settings export of the servers' last answers, which
     * lists are shown from while their server cannot be reached.
     */
    const val ANSWERS_DIR = "answers"
}
