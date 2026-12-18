package com.interviewassistant.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.TimeZone

class EncryptedConfigMigrationTest {
    private val passphrase = "fixture-pass-0123"
    private val iterations = CONFIG_MIGRATION_MIN_ITERATIONS

    private fun fixtureCredentials(): Credentials {
        val profile = ProviderProfile(
            id = "custom-fixture-1",
            name = "Fixture Provider",
            baseUrl = "https://api.example.invalid/v1",
            apiKey = "fake-custom-key-012",
            models = listOf("fixture-model-a", "fixture-model-b"),
            selectedModel = "fixture-model-b",
            protocol = ProviderProtocol.OPENAI_COMPATIBLE,
            manualModels = listOf("fixture-model-a", "fixture-model-b"),
            discoveredModels = listOf("fixture-discovered-model"),
            discoveryCacheKey = "OPENAI_COMPATIBLE:https://api.example.invalid/v1/models:fixture-key-digest",
            supportsImages = true,
        )
        return Credentials(
            deepSeekKey = "fake-deepseek-key-012",
            model = "deepseek-flash",
            doubaoAppId = "fake-doubao-app",
            doubaoToken = "fake-doubao-token-012",
            doubaoResource = "fake-doubao-resource",
            providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id,
            speechProviderId = DOUBAO_ASR_ID,
            deepSeekAsrKey = "fake-asr-key-012",
            offlineAsrLanguage = "zh",
            deepSeekDiscoveredModels = listOf("deepseek-discovered"),
            deepSeekDiscoveryCacheKey = "fixture-deepseek-cache-digest",
            deepSeekSupportsImages = true,
            visionProviderId = CUSTOM_PROVIDER_ID,
            visionCustomProviderId = profile.id,
            visionModel = "fixture-model-a",
            visionSupportsImages = true,
            speechRouteMode = SpeechRouteMode.DUAL_COMPARE.wire,
        )
    }

    private fun expectError(reason: ConfigMigrationError, block: () -> Unit) {
        val failure = assertThrows(ConfigMigrationException::class.java) { block() }
        assertEquals(reason, failure.reason)
        assertFalse(failure.message.orEmpty().contains("fixture"))
        assertFalse(failure.message.orEmpty().contains("fake-"))
    }

    @Test
    fun roundTripWithSecretsRecoversConfigurationAndEnvelopeIsCiphertextOnly() {
        val credentials = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            credentials = credentials,
            passphrase = passphrase,
            includeSecrets = true,
            appVersion = "0.0.12",
            nowEpochMs = 1_700_000_000_000L,
            iterations = iterations,
        )

        val root = JSONObject(envelope)
        assertEquals(setOf("format", "version", "kdf", "cipher"), root.keySet())
        assertEquals(CONFIG_MIGRATION_ENVELOPE_FORMAT, root.getString("format"))
        assertEquals(CONFIG_MIGRATION_VERSION, root.getInt("version"))
        val kdf = root.getJSONObject("kdf")
        assertEquals(CONFIG_MIGRATION_KDF_ALGORITHM, kdf.getString("algorithm"))
        assertEquals(iterations, kdf.getInt("iterations"))
        assertEquals(CONFIG_MIGRATION_SALT_BYTES, Base64.getDecoder().decode(kdf.getString("salt")).size)
        val cipher = root.getJSONObject("cipher")
        assertEquals(CONFIG_MIGRATION_CIPHER_ALGORITHM, cipher.getString("algorithm"))
        assertEquals(CONFIG_MIGRATION_NONCE_BYTES, Base64.getDecoder().decode(cipher.getString("nonce")).size)
        assertTrue(Base64.getDecoder().decode(cipher.getString("ciphertext")).size > CONFIG_MIGRATION_TAG_BITS / 8)

        assertFalse(envelope.contains(credentials.deepSeekKey))
        assertFalse(envelope.contains(credentials.deepSeekAsrKey))
        assertFalse(envelope.contains(credentials.doubaoToken))
        assertFalse(envelope.contains(credentials.providers.single().apiKey))
        assertFalse(envelope.contains("fixture-model-b"))
        assertFalse(envelope.contains(passphrase))

        val imported = EncryptedConfigMigration.readEnvelope(envelope, passphrase)
        assertTrue(imported.preview.includesSecrets)
        assertEquals(1_700_000_000_000L, imported.preview.exportedAtEpochMs)
        assertEquals("0.0.12", imported.preview.appVersion)
        assertEquals("Fixture Provider", imported.preview.textProviderName)
        assertEquals("fixture-model-b", imported.preview.activeTextModel)
        assertEquals(1, imported.preview.customProviderCount)
        assertEquals(listOf("Fixture Provider"), imported.preview.providerNames)
        assertEquals("fixture-model-a", imported.preview.visionModel)
        assertEquals(DOUBAO_ASR_ID, imported.preview.speechProviderId)
        assertEquals(SpeechRouteMode.DUAL_COMPARE.wire, imported.preview.speechRouteMode)
        assertEquals("zh", imported.preview.offlineAsrLanguage)
        assertFalse(imported.toString().contains(credentials.deepSeekKey))
        assertFalse(imported.toString().contains(passphrase))

        val expected = credentialsFromJson(credentialsToJson(credentials))
        val merged = imported.mergeInto(Credentials())
        assertEquals(expected, merged)
        assertEquals(credentials.deepSeekKey, merged.deepSeekKey)
        assertEquals(credentials.deepSeekAsrKey, merged.deepSeekAsrKey)
        assertEquals(credentials.doubaoToken, merged.doubaoToken)
        assertEquals(credentials.providers.single().apiKey, merged.providers.single().apiKey)
        assertEquals(credentials.providers.single().discoveryCacheKey, merged.providers.single().discoveryCacheKey)
    }

    @Test
    fun exportWithoutSecretsDropsKeysTokensAndKeyDerivedCachesButKeepsServiceConfig() {
        val credentials = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            credentials = credentials,
            passphrase = passphrase,
            includeSecrets = false,
            appVersion = "0.0.12",
            nowEpochMs = 1_700_000_000_000L,
            iterations = iterations,
        )
        assertFalse(envelope.contains(credentials.deepSeekKey))
        assertFalse(envelope.contains(credentials.deepSeekAsrKey))
        assertFalse(envelope.contains(credentials.doubaoToken))
        assertFalse(envelope.contains(credentials.providers.single().apiKey))

        val imported = EncryptedConfigMigration.readEnvelope(envelope, passphrase)
        assertFalse(imported.preview.includesSecrets)
        val exported = imported.exportedCredentials
        assertEquals("", exported.deepSeekKey)
        assertEquals("", exported.deepSeekAsrKey)
        assertEquals("", exported.doubaoToken)
        assertEquals("fake-doubao-app", exported.doubaoAppId)
        assertEquals("fake-doubao-resource", exported.doubaoResource)
        assertTrue(exported.deepSeekDiscoveredModels.isEmpty())
        assertEquals("", exported.deepSeekDiscoveryCacheKey)
        val exportedProfile = exported.providers.single()
        assertEquals("", exportedProfile.apiKey)
        assertTrue(exportedProfile.discoveredModels.isEmpty())
        assertEquals("", exportedProfile.discoveryCacheKey)
        assertEquals("Fixture Provider", exportedProfile.name)
        assertEquals("https://api.example.invalid/v1", exportedProfile.baseUrl)
        assertEquals("fixture-model-b", exportedProfile.selectedModel)
        assertEquals(listOf("fixture-model-a", "fixture-model-b"), exportedProfile.manualModels)
        assertEquals(CUSTOM_PROVIDER_ID, exported.activeProviderId)
        assertEquals(exportedProfile.id, exported.activeCustomProviderId)
        assertEquals("fixture-model-a", exported.visionModel)
        assertEquals(DOUBAO_ASR_ID, exported.speechProviderId)
        assertEquals(SpeechRouteMode.DUAL_COMPARE.wire, exported.speechRouteMode)
        assertEquals("zh", exported.offlineAsrLanguage)

        val existingProfile = ProviderProfile(
            id = exportedProfile.id,
            name = "Old Name",
            baseUrl = exportedProfile.baseUrl,
            apiKey = "target-custom-key",
            models = listOf("old-model"),
            selectedModel = "old-model",
            discoveredModels = listOf("old-discovered"),
            discoveryCacheKey = "old-cache",
        )
        val existing = Credentials(
            deepSeekKey = "target-deepseek-key",
            deepSeekAsrKey = "target-asr-key",
            doubaoToken = "target-doubao-token",
            deepSeekDiscoveredModels = listOf("target-deepseek-cache"),
            deepSeekDiscoveryCacheKey = "target-deepseek-cache-key",
            providers = listOf(
                existingProfile,
                ProviderProfile("target-only", "Target Only", "https://target.example.invalid/v1", "target-only-key",
                    listOf("m"), "m"),
            ),
        )
        val merged = imported.mergeInto(existing)
        assertEquals("target-deepseek-key", merged.deepSeekKey)
        assertEquals("target-asr-key", merged.deepSeekAsrKey)
        assertEquals("target-doubao-token", merged.doubaoToken)
        assertEquals(listOf("target-deepseek-cache"), merged.deepSeekDiscoveredModels)
        assertEquals("target-deepseek-cache-key", merged.deepSeekDiscoveryCacheKey)
        val mergedProfile = merged.providers.single()
        assertEquals("target-custom-key", mergedProfile.apiKey)
        assertEquals(listOf("old-discovered"), mergedProfile.discoveredModels)
        assertEquals("old-cache", mergedProfile.discoveryCacheKey)
        assertEquals("fixture-model-b", mergedProfile.selectedModel)

        val fresh = imported.mergeInto(Credentials(deepSeekKey = "target-deepseek-key"))
        assertEquals("target-deepseek-key", fresh.deepSeekKey)
        assertEquals("", fresh.providers.single().apiKey)
        assertTrue(fresh.providers.single().discoveredModels.isEmpty())
        assertEquals("", fresh.providers.single().discoveryCacheKey)
    }

    @Test
    fun eachExportUsesFreshRandomSaltAndNonce() {
        val credentials = fixtureCredentials()
        val first = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val second = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val firstRoot = JSONObject(first)
        val secondRoot = JSONObject(second)
        val firstSalt = firstRoot.getJSONObject("kdf").getString("salt")
        val secondSalt = secondRoot.getJSONObject("kdf").getString("salt")
        val firstNonce = firstRoot.getJSONObject("cipher").getString("nonce")
        val secondNonce = secondRoot.getJSONObject("cipher").getString("nonce")
        val firstCiphertext = firstRoot.getJSONObject("cipher").getString("ciphertext")
        val secondCiphertext = secondRoot.getJSONObject("cipher").getString("ciphertext")
        assertNotEquals(firstSalt, secondSalt)
        assertNotEquals(firstNonce, secondNonce)
        assertNotEquals(firstCiphertext, secondCiphertext)
        assertEquals(
            EncryptedConfigMigration.readEnvelope(first, passphrase).exportedCredentials,
            EncryptedConfigMigration.readEnvelope(second, passphrase).exportedCredentials,
        )
    }

    @Test
    fun wrongPassphraseAndTamperingAreRejectedWithoutChangingExistingConfig() {
        val credentials = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, true, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val existing = fixtureCredentials().copy(deepSeekKey = "target-key", model = "target-model")
        val session = ConfigMigrationImportSession()

        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            EncryptedConfigMigration.readEnvelope(envelope, "wrong-pass-0123")
        }
        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            session.prepare(envelope, "wrong-pass-0123")
        }
        assertNull(session.pending)
        var saved: Credentials? = null
        assertFalse(session.confirm(existing) { saved = it; true })
        assertNull(saved)

        fun tampered(change: (JSONObject) -> Unit): String {
            val root = JSONObject(envelope)
            change(root)
            return root.toString()
        }

        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            EncryptedConfigMigration.readEnvelope(
                tampered { root ->
                    val cipher = root.getJSONObject("cipher")
                    val bytes = Base64.getDecoder().decode(cipher.getString("ciphertext"))
                    bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
                    cipher.put("ciphertext", Base64.getEncoder().encodeToString(bytes))
                },
                passphrase,
            )
        }
        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            EncryptedConfigMigration.readEnvelope(
                tampered { root ->
                    val kdf = root.getJSONObject("kdf")
                    val bytes = Base64.getDecoder().decode(kdf.getString("salt"))
                    bytes[0] = (bytes[0].toInt() xor 1).toByte()
                    kdf.put("salt", Base64.getEncoder().encodeToString(bytes))
                },
                passphrase,
            )
        }
        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            EncryptedConfigMigration.readEnvelope(
                tampered { root ->
                    val cipher = root.getJSONObject("cipher")
                    val bytes = Base64.getDecoder().decode(cipher.getString("nonce"))
                    bytes[0] = (bytes[0].toInt() xor 1).toByte()
                    cipher.put("nonce", Base64.getEncoder().encodeToString(bytes))
                },
                passphrase,
            )
        }
        expectError(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED) {
            EncryptedConfigMigration.readEnvelope(
                tampered { root -> root.getJSONObject("kdf").put("iterations", iterations + 1) },
                passphrase,
            )
        }
        expectError(ConfigMigrationError.UNSUPPORTED_VERSION) {
            EncryptedConfigMigration.readEnvelope(tampered { root -> root.put("version", 2) }, passphrase)
        }
        expectError(ConfigMigrationError.INVALID_FORMAT) {
            EncryptedConfigMigration.readEnvelope(tampered { root -> root.put("format", "other-format") }, passphrase)
        }
    }

    @Test
    fun malformedEnvelopesAndOversizedFilesAreRejected() {
        val credentials = fixtureCredentials()
        val valid = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        expectError(ConfigMigrationError.INVALID_FORMAT) { EncryptedConfigMigration.readEnvelope("", passphrase) }
        expectError(ConfigMigrationError.INVALID_FORMAT) { EncryptedConfigMigration.readEnvelope("not-json", passphrase) }
        expectError(ConfigMigrationError.INVALID_FORMAT) { EncryptedConfigMigration.readEnvelope("{}", passphrase) }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { remove("kdf") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("kdf").put("algorithm", "MD5") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("kdf").put("iterations", 1) }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("kdf").put("salt", "not-base64!") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("kdf").put("salt", "AAAA") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            val oversizedSalt = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("kdf").put("salt", oversizedSalt) }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_CIPHER) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { remove("cipher") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_CIPHER) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("cipher").put("algorithm", "AES-CBC") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_CIPHER) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("cipher").put("nonce", "AAAA") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_CIPHER) {
            EncryptedConfigMigration.readEnvelope(
                JSONObject(valid).apply { getJSONObject("cipher").put("ciphertext", "AAAA") }.toString(), passphrase,
            )
        }
        expectError(ConfigMigrationError.FILE_TOO_LARGE) {
            EncryptedConfigMigration.readEnvelope("x".repeat(CONFIG_MIGRATION_MAX_FILE_BYTES + 1), passphrase)
        }
        expectError(ConfigMigrationError.FILE_TOO_LARGE) {
            readConfigMigrationText(ByteArray(11).inputStream(), maxBytes = 10)
        }
        assertEquals("abc", readConfigMigrationText("abc".byteInputStream(), maxBytes = 10))
    }

    @Test
    fun passphraseAndIterationBoundsAreEnforced() {
        val credentials = fixtureCredentials()
        expectError(ConfigMigrationError.PASSPHRASE_TOO_SHORT) {
            EncryptedConfigMigration.createEnvelope(credentials, "short", false, "0.0.12")
        }
        val valid = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        expectError(ConfigMigrationError.PASSPHRASE_TOO_SHORT) {
            EncryptedConfigMigration.readEnvelope(valid, "short")
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.createEnvelope(
                credentials, passphrase, false, "0.0.12", iterations = CONFIG_MIGRATION_MIN_ITERATIONS - 1,
            )
        }
        expectError(ConfigMigrationError.INVALID_KDF) {
            EncryptedConfigMigration.createEnvelope(
                credentials, passphrase, false, "0.0.12", iterations = CONFIG_MIGRATION_MAX_ITERATIONS + 1,
            )
        }
        assertTrue(CONFIG_MIGRATION_DEFAULT_ITERATIONS >= 210_000)
    }

    @Test
    fun payloadFormatVersionAndCredentialValidationAreStrict() {
        val credentials = fixtureCredentials()
        val payload = JSONObject()
            .put("format", CONFIG_MIGRATION_PAYLOAD_FORMAT)
            .put("version", CONFIG_MIGRATION_VERSION)
            .put("exportedAtEpochMs", 1_700_000_000_000L)
            .put("appVersion", "0.0.12")
            .put("includesSecrets", false)
            .put("credentials", credentialsToJson(withoutSecrets(credentials)))
        fun sealed(value: JSONObject) = EncryptedConfigMigration.sealPayload(value.toString(), passphrase, iterations)

        expectError(ConfigMigrationError.UNSUPPORTED_VERSION) {
            EncryptedConfigMigration.readEnvelope(
                sealed(JSONObject(payload.toString()).put("version", 2)), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_PAYLOAD) {
            EncryptedConfigMigration.readEnvelope(
                sealed(JSONObject(payload.toString()).put("format", "other-payload")), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_PAYLOAD) {
            EncryptedConfigMigration.readEnvelope(
                sealed(JSONObject(payload.toString()).apply { remove("credentials") }), passphrase,
            )
        }
        expectError(ConfigMigrationError.INVALID_PAYLOAD) {
            EncryptedConfigMigration.readEnvelope(
                sealed(JSONObject(payload.toString()).put("includesSecrets", "false")), passphrase,
            )
        }
        val invalidCredentials = JSONObject(payload.toString()).apply {
            getJSONObject("credentials").getJSONArray("providers").getJSONObject(0)
                .put("selectedModel", "not-in-models")
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            EncryptedConfigMigration.readEnvelope(sealed(invalidCredentials), passphrase)
        }

        // Defense in depth: a payload that claims no secrets must never expose secret fields.
        val withSecrets = JSONObject(payload.toString())
            .put("includesSecrets", false)
            .put("credentials", credentialsToJson(credentials))
        val imported = EncryptedConfigMigration.readEnvelope(sealed(withSecrets), passphrase)
        assertFalse(imported.preview.includesSecrets)
        assertEquals("", imported.exportedCredentials.deepSeekKey)
        assertEquals("", imported.exportedCredentials.doubaoToken)
        assertEquals("", imported.exportedCredentials.providers.single().apiKey)

        val profile = credentials.providers.single()
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(credentials.copy(activeCustomProviderId = "missing"))
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(credentials.copy(providers = listOf(profile.copy(id = ""))))
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(credentials.copy(providers = listOf(profile.copy(baseUrl = "http://insecure.example.invalid/v1"))))
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(credentials.copy(speechProviderId = "unknown-asr"))
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(credentials.copy(providers = listOf(profile, profile)))
        }
    }

    @Test
    fun cancelledOrFailedImportNeverChangesStoredConfiguration() {
        val credentials = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val existing = Credentials(deepSeekKey = "target-key", model = "target-model")
        var store = existing
        val session = ConfigMigrationImportSession()

        val first = session.prepare(envelope, passphrase)
        assertNotNull(session.pending)
        assertFalse(first.preview.includesSecrets)
        session.cancel()
        assertNull(session.pending)
        assertFalse(session.confirm(existing) { merged -> store = merged; true })
        assertEquals(existing, store)

        session.prepare(envelope, passphrase)
        var attempted: Credentials? = null
        assertFalse(session.confirm(existing) { merged ->
            attempted = merged
            false
        })
        assertNotNull(attempted)
        assertEquals(existing, store)
        assertNotNull(session.pending)

        assertFalse(session.confirm(existing) { throw IllegalStateException("fixture save failure") })
        assertEquals(existing, store)
        assertNotNull(session.pending)

        var saved: Credentials? = null
        assertTrue(session.confirm(existing) { merged ->
            saved = merged
            store = merged
            true
        })
        assertNull(session.pending)
        assertNotNull(saved)
        assertEquals("target-key", store.deepSeekKey)
        assertEquals("fixture-model-b", store.providers.single().selectedModel)
        assertEquals("", store.providers.single().apiKey)
        assertEquals(store, credentialsFromJson(credentialsToJson(store)))
    }

    @Test
    fun confirmAbortsWithoutSavingWhenExistingConfigLoadFails() {
        val source = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            source, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val existing = Credentials(deepSeekKey = "target-key", model = "target-model")
        var stored = existing
        var saveCalls = 0
        val session = ConfigMigrationImportSession()
        session.prepare(envelope, passphrase)

        val failed = session.confirm(
            loadExisting = { CredentialLoadResult.Failed },
            save = { merged -> saveCalls++; stored = merged; true },
        )
        assertEquals(ConfigMigrationApplyResult.ExistingConfigUnreadable, failed)
        assertEquals(0, saveCalls)
        assertEquals(existing, stored)
        assertNotNull(session.pending)

        val thrown = session.confirm(
            loadExisting = { throw IllegalStateException("fixture load failure fake-key-012") },
            save = { merged -> saveCalls++; stored = merged; true },
        )
        assertEquals(ConfigMigrationApplyResult.ExistingConfigUnreadable, thrown)
        assertEquals(0, saveCalls)
        assertEquals(existing, stored)
        assertNotNull(session.pending)
    }

    @Test
    fun confirmWithEmptyExistingConfigAppliesImportOnFirstUse() {
        val source = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            source, passphrase, true, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val session = ConfigMigrationImportSession()
        session.prepare(envelope, passphrase)
        var stored: Credentials? = null
        val result = session.confirm(
            loadExisting = { CredentialLoadResult.Empty },
            save = { merged -> stored = merged; true },
        )
        val applied = result as? ConfigMigrationApplyResult.Applied
        assertNotNull(applied)
        assertEquals(stored, applied!!.credentials)
        assertEquals("fake-deepseek-key-012", stored?.deepSeekKey)
        assertEquals("fake-custom-key-012", stored?.providers?.single()?.apiKey)
        assertEquals("fixture-model-b", stored?.providers?.single()?.selectedModel)
        assertEquals(credentialsFromJson(credentialsToJson(source)), stored)
        assertNull(session.pending)
    }

    @Test
    fun confirmMergesIntoExistingConfigAndPreservesMatchingEndpointKeys() {
        val source = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            source, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val importedProfile = source.providers.single()
        val existingProfile = ProviderProfile(
            id = importedProfile.id,
            name = "Target Provider",
            baseUrl = importedProfile.baseUrl,
            apiKey = "target-custom-key",
            models = listOf("target-model"),
            selectedModel = "target-model",
            protocol = importedProfile.protocol,
            manualModels = listOf("target-model"),
            discoveredModels = listOf("target-discovered"),
            discoveryCacheKey = "target-cache",
        )
        val existing = Credentials(
            deepSeekKey = "target-deepseek-key",
            model = "target-model",
            deepSeekAsrKey = "target-asr-key",
            doubaoToken = "target-doubao-token",
            providers = listOf(existingProfile),
        )
        val session = ConfigMigrationImportSession()
        session.prepare(envelope, passphrase)
        var stored: Credentials? = null
        val result = session.confirm(
            loadExisting = { CredentialLoadResult.Loaded(existing) },
            save = { merged -> stored = merged; true },
        )
        val applied = result as? ConfigMigrationApplyResult.Applied
        assertNotNull(applied)
        val merged = stored!!
        assertEquals(merged, applied!!.credentials)
        assertEquals("target-deepseek-key", merged.deepSeekKey)
        assertEquals("target-asr-key", merged.deepSeekAsrKey)
        assertEquals("target-doubao-token", merged.doubaoToken)
        assertEquals("Fixture Provider", merged.providers.single().name)
        assertEquals("target-custom-key", merged.providers.single().apiKey)
        assertEquals("fixture-model-b", merged.providers.single().selectedModel)
        assertNull(session.pending)
    }

    @Test
    fun cancelAndFailedSaveWithExistingConfigLoaderProtectStoredConfiguration() {
        val source = fixtureCredentials()
        val envelope = EncryptedConfigMigration.createEnvelope(
            source, passphrase, true, "0.0.12", 1_700_000_000_000L, iterations,
        )
        val existing = Credentials(deepSeekKey = "target-key", model = "target-model")
        var stored = existing
        var saveCalls = 0
        val session = ConfigMigrationImportSession()
        session.prepare(envelope, passphrase)
        session.cancel()
        assertNull(session.pending)
        val cancelled = session.confirm(
            loadExisting = { CredentialLoadResult.Loaded(existing) },
            save = { saveCalls++; true },
        )
        assertEquals(ConfigMigrationApplyResult.NoPendingImport, cancelled)
        assertEquals(0, saveCalls)
        assertEquals(existing, stored)

        session.prepare(envelope, passphrase)
        val rejected = session.confirm(
            loadExisting = { CredentialLoadResult.Loaded(existing) },
            save = { saveCalls++; false },
        )
        assertEquals(ConfigMigrationApplyResult.Failed, rejected)
        assertEquals(1, saveCalls)
        assertEquals(existing, stored)
        assertNotNull(session.pending)

        val thrown = session.confirm(
            loadExisting = { CredentialLoadResult.Loaded(existing) },
            save = { throw IllegalStateException("fixture save failure") },
        )
        assertEquals(ConfigMigrationApplyResult.Failed, thrown)
        assertEquals(existing, stored)
        assertNotNull(session.pending)

        var saved: Credentials? = null
        val applied = session.confirm(
            loadExisting = { CredentialLoadResult.Loaded(existing) },
            save = { merged -> saved = merged; stored = merged; true },
        )
        assertTrue(applied is ConfigMigrationApplyResult.Applied)
        assertNull(session.pending)
        assertEquals(saved, stored)
        assertEquals("fake-deepseek-key-012", stored.deepSeekKey)
    }

    @Test
    fun noSecretImportKeepsTargetKeysOnlyWhenProviderEndpointAndProtocolAreUnchanged() {
        val source = fixtureCredentials()
        val exported = EncryptedConfigMigration.readEnvelope(
            EncryptedConfigMigration.createEnvelope(
                source, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
            ),
            passphrase,
        )
        val importedProfile = exported.exportedCredentials.providers.single()
        val existingProfile = ProviderProfile(
            id = importedProfile.id,
            name = importedProfile.name,
            baseUrl = importedProfile.baseUrl,
            apiKey = "target-custom-key",
            models = listOf("target-model"),
            selectedModel = "target-model",
            protocol = importedProfile.protocol,
            manualModels = listOf("target-model"),
            discoveredModels = listOf("target-discovered"),
            discoveryCacheKey = "target-cache",
        )
        val existing = Credentials(
            deepSeekKey = "target-deepseek-key",
            deepSeekAsrKey = "target-asr-key",
            doubaoToken = "target-doubao-token",
            providers = listOf(existingProfile),
        )
        val unchanged = exported.mergeInto(existing)
        val unchangedProfile = unchanged.providers.single()
        assertEquals("target-custom-key", unchangedProfile.apiKey)
        assertEquals(listOf("target-discovered"), unchangedProfile.discoveredModels)
        assertEquals("target-cache", unchangedProfile.discoveryCacheKey)
        assertEquals("target-deepseek-key", unchanged.deepSeekKey)
        assertEquals("target-asr-key", unchanged.deepSeekAsrKey)
        assertEquals("target-doubao-token", unchanged.doubaoToken)

        val movedProfile = existingProfile.copy(baseUrl = "https://old.example.invalid/v1")
        val moved = exported.mergeInto(existing.copy(providers = listOf(movedProfile)))
        val movedResult = moved.providers.single()
        assertEquals("", movedResult.apiKey)
        assertTrue(movedResult.discoveredModels.isEmpty())
        assertEquals("", movedResult.discoveryCacheKey)
        assertEquals("target-deepseek-key", moved.deepSeekKey)

        val changedProtocol = existing.copy(
            providers = listOf(
                existingProfile.copy(
                    protocol = ProviderProtocol.ANTHROPIC_MESSAGES,
                    unrecognizedProtocol = null,
                ),
            ),
        )
        val protocolResult = exported.mergeInto(changedProtocol).providers.single()
        assertEquals("", protocolResult.apiKey)
        assertTrue(protocolResult.discoveredModels.isEmpty())
        assertEquals("", protocolResult.discoveryCacheKey)
    }

    @Test
    fun noSecretExportKeepsSelectedDiscoveredModelAsManualModelForReimport() {
        val profile = ProviderProfile(
            id = "discovered-only-provider",
            name = "Discovered Only",
            baseUrl = "https://discovered.example.invalid/v1",
            apiKey = "fake-discovered-key",
            models = listOf("discovered-only-model"),
            selectedModel = "discovered-only-model",
            protocol = ProviderProtocol.OPENAI_COMPATIBLE,
            manualModels = emptyList(),
            discoveredModels = listOf("discovered-only-model", "other-discovered"),
            discoveryCacheKey = "digest-of-fake-key",
        )
        val credentials = Credentials(
            providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id,
            visionProviderId = CUSTOM_PROVIDER_ID,
            visionCustomProviderId = profile.id,
            visionModel = "discovered-only-model",
        )
        val imported = EncryptedConfigMigration.readEnvelope(
            EncryptedConfigMigration.createEnvelope(
                credentials, passphrase, false, "0.0.12", 1_700_000_000_000L, iterations,
            ),
            passphrase,
        )
        val exportedProfile = imported.exportedCredentials.providers.single()
        assertEquals(listOf("discovered-only-model"), exportedProfile.manualModels)
        assertEquals(listOf("discovered-only-model"), exportedProfile.models)
        assertEquals("discovered-only-model", exportedProfile.selectedModel)
        assertTrue(exportedProfile.discoveredModels.isEmpty())
        assertEquals("", exportedProfile.discoveryCacheKey)
        val merged = imported.mergeInto(Credentials())
        assertEquals("discovered-only-model", merged.providers.single().selectedModel)
        assertEquals(listOf("discovered-only-model"), merged.providers.single().models)
    }

    @Test
    fun importNormalizesWhitespaceAndRejectsOversizedModelLists() {
        val profile = fixtureCredentials().providers.single()
        val raw = Credentials(
            deepSeekKey = "  fake-key  ",
            model = "  deepseek-flash  ",
            providers = listOf(
                profile.copy(
                    id = " custom-id ",
                    name = "  Trimmed Provider  ",
                    baseUrl = "  https://api.example.invalid/v1  ",
                    apiKey = "  fake-key  ",
                    models = listOf("  model-a  ", "model-b"),
                    selectedModel = "  model-a  ",
                    manualModels = listOf("  model-a  ", "model-b"),
                ),
            ),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = " custom-id ",
            speechRouteMode = SpeechRouteMode.LOCAL_ONLY.wire,
            speechProviderId = DOUBAO_ASR_ID,
            offlineAsrLanguage = "zh",
        )
        validateImportedCredentials(raw)
        val normalized = normalizeImportedCredentials(raw)
        validateImportedCredentials(normalized)
        assertEquals("fake-key", normalized.deepSeekKey)
        assertEquals("deepseek-flash", normalized.model)
        assertEquals(LOCAL_ASR_ID, normalized.speechProviderId)
        val normalizedProfile = normalized.providers.single()
        assertEquals("custom-id", normalizedProfile.id)
        assertEquals("Trimmed Provider", normalizedProfile.name)
        assertEquals("https://api.example.invalid/v1", normalizedProfile.baseUrl)
        assertEquals("model-a", normalizedProfile.selectedModel)
        assertEquals(listOf("model-a", "model-b"), normalizedProfile.models)

        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(
                raw.copy(
                    providers = listOf(
                        profile.copy(manualModels = List(CONFIG_MIGRATION_MAX_MANUAL_MODELS + 1) { "m$it" }),
                    ),
                ),
            )
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(
                raw.copy(
                    providers = listOf(
                        profile.copy(discoveredModels = List(CONFIG_MIGRATION_MAX_DISCOVERED_MODELS + 1) { "m$it" }),
                    ),
                ),
            )
        }
        expectError(ConfigMigrationError.INVALID_CREDENTIALS) {
            validateImportedCredentials(raw.copy(offlineAsrLanguage = "unsupported"))
        }
    }

    @Test
    fun previewAndFileNameHelpersDoNotExposeSecrets() {
        val credentials = fixtureCredentials()
        val imported = EncryptedConfigMigration.readEnvelope(
            EncryptedConfigMigration.createEnvelope(
                credentials, passphrase, true, "0.0.12", 1_700_000_000_000L, iterations,
            ),
            passphrase,
        )
        val previewText = imported.preview.toString()
        assertFalse(previewText.contains(credentials.deepSeekKey))
        assertFalse(previewText.contains(credentials.deepSeekAsrKey))
        assertFalse(previewText.contains(credentials.doubaoToken))
        assertFalse(previewText.contains(credentials.providers.single().apiKey))
        assertFalse(previewText.contains(passphrase))
        assertEquals(
            "interview-config-20231114-221320.iacfg",
            suggestConfigMigrationFileName(1_700_000_000_000L, TimeZone.getTimeZone("UTC")),
        )
    }

    @Test
    fun exportWithoutSecretsStripsNewRealtimeAsrSecretsAndSupportsNewProviders() {
        for (providerId in listOf(QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID)) {
            val credentials = fixtureCredentials().copy(
                speechProviderId = providerId,
                dashScopeAsrKey = "fake-dashscope-secret-012",
                dashScopeAsrEndpoint = "wss://dashscope.example.invalid/realtime",
                dashScopeFunAsrEndpoint = "wss://dashscope.example.invalid/inference",
                tencentAsrAppId = "1250000001",
                tencentAsrSecretId = "fake-tencent-id-012",
                tencentAsrSecretKey = "fake-tencent-key-012",
                tencentAsrEngineModel = "16k_zh",
            )
            val envelope = EncryptedConfigMigration.createEnvelope(
                credentials = credentials,
                passphrase = passphrase,
                includeSecrets = false,
                appVersion = "0.0.13",
                nowEpochMs = 1_700_000_000_000L,
                iterations = iterations,
            )
            val imported = EncryptedConfigMigration.readEnvelope(envelope, passphrase)
            assertEquals(providerId, imported.preview.speechProviderId)
            val exported = imported.exportedCredentials
            assertEquals("", exported.dashScopeAsrKey)
            assertEquals("", exported.tencentAsrSecretId)
            assertEquals("", exported.tencentAsrSecretKey)
            assertEquals("wss://dashscope.example.invalid/realtime", exported.dashScopeAsrEndpoint)
            assertEquals("wss://dashscope.example.invalid/inference", exported.dashScopeFunAsrEndpoint)
            assertEquals("1250000001", exported.tencentAsrAppId)
            assertEquals("16k_zh", exported.tencentAsrEngineModel)

            val existing = Credentials(
                dashScopeAsrKey = "existing-dashscope-key",
                tencentAsrSecretId = "existing-tencent-id",
                tencentAsrSecretKey = "existing-tencent-key",
            )
            val merged = imported.mergeInto(existing)
            assertEquals("existing-dashscope-key", merged.dashScopeAsrKey)
            assertEquals("existing-tencent-id", merged.tencentAsrSecretId)
            assertEquals("existing-tencent-key", merged.tencentAsrSecretKey)
        }
    }
}
