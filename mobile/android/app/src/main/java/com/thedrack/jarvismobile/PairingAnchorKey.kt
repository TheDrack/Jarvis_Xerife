package com.thedrack.jarvismobile

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Chave da âncora de pareamento: EC secp256r1 (P-256) gerada dentro do
 * Android Keystore, alias [ALIAS], PURPOSE_SIGN + DIGEST_SHA256, não
 * exportável. A chave privada nunca sai do Keystore; só a pública
 * (SubjectPublicKeyInfo DER) e assinaturas são expostas, para enrollment/pin
 * no repositório e verificação pela CLI.
 *
 * Sem exigência de biometria/PIN por assinatura: o gate é o diálogo de
 * confirmação de um toque na [PairingAnchorActivity]. Se o alias já existir
 * com outro algoritmo, falha alto em vez de apagar — apagar trocaria a
 * identidade pinada silenciosamente.
 */
object PairingAnchorKey {
    const val ALIAS = "jarvis_pairing_anchor"

    /** Chave pública em SubjectPublicKeyInfo DER (gera a chave se não existir). */
    fun publicKeyDer(): ByteArray =
        getOrCreateKeyPair().public.encoded
            ?: throw IllegalStateException("Keystore não retornou a chave pública em DER")

    /** Assina com SHA256withECDSA; retorno é a assinatura DER crua. */
    fun sign(data: ByteArray): ByteArray {
        val keyPair = getOrCreateKeyPair()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(data)
        val signature = signer.sign()
        // Autoverificação: nunca entregar assinatura que a própria chave
        // pública não valida (pega Keystore degradado antes da CLI).
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(keyPair.public)
        verifier.update(data)
        check(verifier.verify(signature)) { "assinatura da âncora não autoverificou" }
        return signature
    }

    private fun getOrCreateKeyPair(): KeyPair {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getEntry(ALIAS, null)
        if (existing != null) {
            val privateEntry = existing as? KeyStore.PrivateKeyEntry
                ?: throw IllegalStateException(
                    "alias $ALIAS existe no Keystore mas não é uma chave privada; " +
                        "não vou apagar nem substituir a âncora"
                )
            val privateKey: PrivateKey = privateEntry.privateKey
            if (privateKey.algorithm != KeyProperties.KEY_ALGORITHM_EC) {
                throw IllegalStateException(
                    "alias $ALIAS existe com algoritmo ${privateKey.algorithm}, " +
                        "esperado EC; não vou apagar nem substituir a âncora"
                )
            }
            val publicKey: PublicKey = privateEntry.certificate.publicKey
            return KeyPair(publicKey, privateKey)
        }

        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            "AndroidKeyStore"
        )
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKeyPair()
    }
}
