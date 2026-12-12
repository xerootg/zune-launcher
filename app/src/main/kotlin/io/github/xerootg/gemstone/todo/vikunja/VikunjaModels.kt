package io.github.xerootg.gemstone.todo.vikunja

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** How a Vikunja server answers: unknown fields skipped, a null where a value has a default read as the default. */
internal val VikunjaJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
}

/** The server's public facts: its version, where its web pages are, and how one signs in (a user name and password go to the same place for local and LDAP accounts). */
@Serializable
data class VikunjaInfo(
    val version: String = "",
    @SerialName("frontend_url") val frontendUrl: String = "",
    val auth: VikunjaAuthInfo = VikunjaAuthInfo(),
)

@Serializable
data class VikunjaAuthInfo(
    val local: VikunjaLocalAuth = VikunjaLocalAuth(),
    val ldap: VikunjaLocalAuth = VikunjaLocalAuth(),
    @SerialName("openid_connect") val openId: VikunjaOpenIdAuth = VikunjaOpenIdAuth(),
)

@Serializable
data class VikunjaLocalAuth(val enabled: Boolean = false)

@Serializable
data class VikunjaOpenIdAuth(val enabled: Boolean = false, val providers: List<OidcProvider> = emptyList())

/**
 * One OpenID Connect provider the server signs in through: [key] names it in the server's own
 * addresses, [authUrl] is the provider's page to send the owner to. Servers before scopes were
 * configurable send none, and their web pages ask for [DEFAULT_SCOPE].
 */
@Serializable
data class OidcProvider(
    val name: String = "",
    val key: String = "",
    @SerialName("auth_url") val authUrl: String = "",
    @SerialName("client_id") val clientId: String = "",
    val scope: String = "",
) {
    companion object {
        const val DEFAULT_SCOPE = "openid email profile"
    }
}

/** A sign-in's answer: the JWT the API is called with. */
@Serializable
internal data class VikunjaToken(val token: String = "")

@Serializable
internal data class VikunjaUser(
    val id: Long = 0,
    val username: String = "",
    val name: String = "",
    val settings: VikunjaUserSettings = VikunjaUserSettings(),
)

/** The one user setting read: the project new tasks go to, 0 when none is set. */
@Serializable
internal data class VikunjaUserSettings(@SerialName("default_project_id") val defaultProject: Long = 0)

/**
 * A project the owner can see, and the project it sits in ([parent], 0 at the top). The list
 * also holds the server's own views, Favorites and saved filters, under ids of 0 and below,
 * which are not projects a task can be put in.
 */
@Serializable
data class VikunjaProject(
    val id: Long,
    val title: String = "",
    @SerialName("is_archived") val archived: Boolean = false,
    @SerialName("parent_project_id") val parent: Long = 0,
)

@Serializable
internal data class VikunjaLabel(val title: String = "")

/**
 * A task as listed. [dueDate] is RFC 3339 text; a task without a due date carries the zero time
 * (year 1) or none at all.
 */
@Serializable
internal data class VikunjaTask(
    val id: Long,
    val title: String = "",
    val done: Boolean = false,
    @SerialName("due_date") val dueDate: String? = null,
    val priority: Int = 0,
    @SerialName("project_id") val projectId: Long = 0,
    val labels: List<VikunjaLabel>? = null,
    val created: String? = null,
    val description: String? = null,
) {
    /** The due instant in milliseconds, or null without one. */
    val dueMillis: Long? get() = dueOf(dueDate)

    /** When the server made it, in milliseconds, or null when it does not say. */
    val createdMillis: Long? get() = dueOf(created)

    companion object {
        /** [text] as an instant in milliseconds; null for none, the zero time or text that is not a time. */
        fun dueOf(text: String?): Long? {
            if (text.isNullOrBlank()) return null
            return try {
                OffsetDateTime.parse(text).takeIf { it.year > 1 }?.toInstant()?.toEpochMilli()
            } catch (e: DateTimeParseException) {
                null
            }
        }
    }
}
