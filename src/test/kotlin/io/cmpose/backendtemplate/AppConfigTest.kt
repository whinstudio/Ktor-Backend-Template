package io.cmpose.backendtemplate

import io.cmpose.backendtemplate.config.AppConfig
import io.cmpose.backendtemplate.config.ConfigException
import io.cmpose.backendtemplate.config.MemberEmailVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppConfigTest {
    private val required = mapOf(
        "DATABASE_URL" to "jdbc:postgresql://db/cmpose_app",
        "DATABASE_USER" to "cmpose_app",
        "DATABASE_PASSWORD" to "secret",
        "FIREBASE_PROJECT_ID" to "example-project",
        "FILES_DIR" to "/data/files",
    )
    private val quotaVars = listOf(
        "MAX_STORAGE_BYTES_PER_USER",
        "MAX_FILES_PER_USER",
        // cmpose:sample
        // cmpose:sharing-off: "MAX_ITEMS_PER_USER",
        "MAX_ITEMS_PER_SPACE",
        // /cmpose:sample
        // cmpose:sharing
        "MAX_SPACES_PER_USER",
        "MAX_MEMBERS_PER_SPACE",
        "MAX_PENDING_INVITES_PER_SPACE",
        // /cmpose:sharing
    )

    @Test
    fun missingRequiredListsAllNames() {
        val error = assertFailsWith<ConfigException> { AppConfig.fromEnv(emptyMap()) }
        assertEquals(
            listOf("DATABASE_URL", "DATABASE_USER", "DATABASE_PASSWORD", "FIREBASE_PROJECT_ID", "FILES_DIR"),
            error.missing,
        )
    }

    @Test
    fun blankRequiredCountsAsMissing() {
        val error = assertFailsWith<ConfigException> { AppConfig.fromEnv(required + ("FILES_DIR" to " ")) }
        assertEquals(listOf("FILES_DIR"), error.missing)
    }

    @Test
    fun malformedNumberIsRejected() {
        val error = assertFailsWith<ConfigException> { AppConfig.fromEnv(required + ("PORT" to "eighty")) }
        assertEquals(listOf("PORT"), error.invalid)
        assertFalse("eighty" in error.message.orEmpty(), "the value itself stays out of the message")
    }

    @Test
    fun defaultsApplied() {
        val config = AppConfig.fromEnv(required)
        assertEquals(8080, config.port)
        assertEquals(120, config.rateLimitPerMinute)
        assertEquals(10_485_760L, config.maxUploadBytes)
        assertEquals(4, config.maxConcurrentUploads)
        assertEquals(8, config.maxConcurrentDownloads)
        assertEquals(16, config.maxConcurrentJsonBodies)
        assertNull(config.minClientVersion)
        assertEquals("dev", config.appVersion)
    }

    @Test
    fun jsonBodyLimitDefaultsTo64KiB() {
        assertEquals(65_536L, AppConfig.fromEnv(required).maxJsonBytes)
    }

    @Test
    fun explicitJsonBodyLimitWins() {
        assertEquals(1_048_576L, AppConfig.fromEnv(required + ("MAX_JSON_BYTES" to "1048576")).maxJsonBytes)
    }

    @Test
    fun quotaDefaults() {
        val config = AppConfig.fromEnv(required)
        assertEquals(104_857_600L, config.maxStorageBytesPerUser)
        assertEquals(10_000, config.maxFilesPerUser)
        // cmpose:sample
        // cmpose:sharing-off: assertEquals(10_000, config.maxItemsPerUser)
        assertEquals(10_000, config.maxItemsPerSpace)
        // /cmpose:sample
        // cmpose:sharing
        assertEquals(20, config.maxSpacesPerUser)
        assertEquals(50, config.maxMembersPerSpace)
        assertEquals(20, config.maxPendingInvitesPerSpace)
        // /cmpose:sharing
    }

    @Test
    fun zeroTurnsAQuotaOff() {
        val config = AppConfig.fromEnv(required + quotaVars.associateWith { "0" })
        assertEquals(0L, config.maxStorageBytesPerUser)
        assertEquals(0, config.maxFilesPerUser)
        // cmpose:sample
        // cmpose:sharing-off: assertEquals(0, config.maxItemsPerUser)
        assertEquals(0, config.maxItemsPerSpace)
        // /cmpose:sample
        // cmpose:sharing
        assertEquals(0, config.maxSpacesPerUser)
        assertEquals(0, config.maxMembersPerSpace)
        assertEquals(0, config.maxPendingInvitesPerSpace)
        // /cmpose:sharing
    }

    @Test
    fun negativeOrMalformedQuotaIsRejected() {
        for (value in listOf("-1", "abc")) {
            val error = assertFailsWith<ConfigException> {
                AppConfig.fromEnv(required + quotaVars.associateWith { value })
            }
            assertEquals(quotaVars, error.invalid, "value $value")
        }
    }

    @Test
    fun explicitCountQuotasWin() {
        val config = AppConfig.fromEnv(
            required + mapOf(
                "MAX_FILES_PER_USER" to "2",
                // cmpose:sample
                // cmpose:sharing-off: "MAX_ITEMS_PER_USER" to "3",
                "MAX_ITEMS_PER_SPACE" to "3",
                // /cmpose:sample
            )
        )
        assertEquals(2, config.maxFilesPerUser)
        // cmpose:sample
        // cmpose:sharing-off: assertEquals(3, config.maxItemsPerUser)
        assertEquals(3, config.maxItemsPerSpace)
        // /cmpose:sample
    }

    @Test
    fun badFileCountQuotaIsReportedByName() =
        assertReportedByName("MAX_FILES_PER_USER", "-1", "1.5", "99999999999", "many")

    // cmpose:sample
    @Test
    fun badItemCountQuotaIsReportedByName() =
        // cmpose:sharing-off: assertReportedByName("MAX_ITEMS_PER_USER", "-1", "1.5", "99999999999", "many")
        assertReportedByName("MAX_ITEMS_PER_SPACE", "-1", "1.5", "99999999999", "many")
    // /cmpose:sample

    @Test
    fun orphanSweepDefaultsAndOffSwitch() {
        val defaults = AppConfig.fromEnv(required)
        assertEquals(60L, defaults.orphanSweepIntervalMinutes)
        assertEquals(60L, defaults.orphanSweepMinAgeMinutes)
        val off = AppConfig.fromEnv(required + ("ORPHAN_SWEEP_INTERVAL_MINUTES" to "0"))
        assertEquals(0L, off.orphanSweepIntervalMinutes)
    }

    @Test
    fun badOrphanSweepIntervalIsReportedByName() = assertReportedByName("ORPHAN_SWEEP_INTERVAL_MINUTES", "-1", "hourly")

    // A minimum age of 0 could remove an upload whose row is still on its way.
    @Test
    fun badOrphanSweepMinAgeIsReportedByName() = assertReportedByName("ORPHAN_SWEEP_MIN_AGE_MINUTES", "0", "-5", "old")

    // cmpose:sharing
    @Test
    fun memberEmailVisibility() {
        assertEquals(MemberEmailVisibility.OWNERS, AppConfig.fromEnv(required).memberEmailsVisibleTo)
        val owners = AppConfig.fromEnv(required + ("MEMBER_EMAILS_VISIBLE_TO" to "owners"))
        assertEquals(MemberEmailVisibility.OWNERS, owners.memberEmailsVisibleTo)
        val members = AppConfig.fromEnv(required + ("MEMBER_EMAILS_VISIBLE_TO" to "members"))
        assertEquals(MemberEmailVisibility.MEMBERS, members.memberEmailsVisibleTo)
    }

    @Test
    fun badMemberEmailVisibilityIsReportedByName() =
        assertReportedByName("MEMBER_EMAILS_VISIBLE_TO", "everyone", "OWNERS", "owner")
    // /cmpose:sharing

    @Test
    fun toStringHidesPassword() {
        val config = AppConfig.fromEnv(required)
        assertFalse("secret" in config.toString())
    }

    @Test
    fun corsListParsed() {
        val config = AppConfig.fromEnv(required + ("CORS_ALLOWED_ORIGINS" to "https://a.test, https://b.test"))
        assertEquals(listOf("https://a.test", "https://b.test"), config.corsAllowedOrigins)
    }

    @Test
    fun signInProvidersDefault() {
        val config = AppConfig.fromEnv(required)
        assertEquals(listOf("password", "google.com", "apple.com"), config.allowedSignInProviders)
    }

    @Test
    fun signInProvidersParsed() {
        val config = AppConfig.fromEnv(required + ("ALLOWED_SIGN_IN_PROVIDERS" to "password, phone"))
        assertEquals(listOf("password", "phone"), config.allowedSignInProviders)
    }

    /** A comma-only value counts as unset: never "allow nothing", never "allow everything". */
    @Test
    fun signInProvidersCommaOnlyIsDefault() {
        val config = AppConfig.fromEnv(required + ("ALLOWED_SIGN_IN_PROVIDERS" to " , "))
        assertEquals(listOf("password", "google.com", "apple.com"), config.allowedSignInProviders)
    }

    @Test
    fun malformedSignInProviderIsRejected() {
        for (value in listOf("Google.com", "google com")) {
            val error = assertFailsWith<ConfigException> {
                AppConfig.fromEnv(required + ("ALLOWED_SIGN_IN_PROVIDERS" to value))
            }
            assertEquals(listOf("ALLOWED_SIGN_IN_PROVIDERS"), error.invalid, "value $value")
            assertFalse(value in error.message.orEmpty(), "the value itself stays out of the message")
        }
    }

    @Test
    fun identityPlatformProviderIdsAreAccepted() {
        // OIDC and SAML provider ids may hold hyphens and underscores.
        val value = "password, oidc.my-idp, saml.acme_sso"
        val config = AppConfig.fromEnv(required + ("ALLOWED_SIGN_IN_PROVIDERS" to value))
        assertEquals(listOf("password", "oidc.my-idp", "saml.acme_sso"), config.allowedSignInProviders)
    }

    @Test
    fun badMaxConcurrentDownloadsIsReportedByName() = assertReportedByName("MAX_CONCURRENT_DOWNLOADS", "0", "-3", "many")

    @Test
    fun badMaxConcurrentJsonBodiesIsReportedByName() =
        assertReportedByName("MAX_CONCURRENT_JSON_BODIES", "0", "-3", "many")

    @Test
    fun badTrustedProxyIsReportedByName() = assertReportedByName("TRUSTED_PROXIES", "10.0.0.0/33", "not-an-ip")

    @Test
    fun badMinClientVersionIsReportedByName() = assertReportedByName("MIN_CLIENT_VERSION", "1.2", "v1.2.3")

    @Test
    fun badCorsOriginIsReportedByName() = assertReportedByName(
        "CORS_ALLOWED_ORIGINS",
        "example.com",
        "https://a.com/",
        "https://a.com/x",
        "ftp://a.com",
        "https://a.com?x=1",
        "https://user@a.com",
        "https://a.com#x",
    )

    @Test
    fun goodProxyVersionAndCorsValuesStillLoad() {
        val config = AppConfig.fromEnv(
            required + mapOf(
                "TRUSTED_PROXIES" to "10.0.0.0/8, 192.168.1.1",
                "MIN_CLIENT_VERSION" to "2.0.0",
                "CORS_ALLOWED_ORIGINS" to "https://app.example.com, http://localhost:3000",
            )
        )
        assertEquals(listOf("10.0.0.0/8", "192.168.1.1"), config.trustedProxies)
        assertEquals("2.0.0", config.minClientVersion)
        assertEquals(listOf("https://app.example.com", "http://localhost:3000"), config.corsAllowedOrigins)
    }

    private fun assertReportedByName(name: String, vararg values: String) {
        for (value in values) {
            val error = assertFailsWith<ConfigException>("value $value") { AppConfig.fromEnv(required + (name to value)) }
            assertEquals(listOf(name), error.invalid, "value $value")
            assertTrue(name in error.message.orEmpty(), "value $value")
            assertFalse(value in error.message.orEmpty(), "the value itself stays out of the message")
        }
    }
}
