package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.Instant

class AwsSigV4SignerTest {

    private val awsExampleCredentials = StorageCredentials(
        accessKeyId = "AKIAIOSFODNN7EXAMPLE",
        secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
    )
    private val awsExampleTimestamp: Instant = Instant.parse("2013-05-24T00:00:00Z")

    @Test
    fun matchesOfficialAwsListObjectsVector() {
        val signed = AwsSigV4Signer.sign(
            method = "GET",
            canonicalUriPath = "/",
            queryParams = listOf("max-keys" to "2", "prefix" to "J"),
            headersToSign = mapOf("host" to "examplebucket.s3.amazonaws.com"),
            payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
            credentials = awsExampleCredentials,
            region = "us-east-1",
            timestampUtc = awsExampleTimestamp
        )
        assertEquals(
            "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7",
            signed.signature
        )
        assertEquals("host;x-amz-content-sha256;x-amz-date", signed.signedHeaders)
        assertFalse(signed.toString().contains(signed.signature))
    }

    @Test
    fun matchesOfficialAwsPutObjectVector() {
        val payload = "Welcome to Amazon S3.".toByteArray(StandardCharsets.UTF_8)
        val payloadHash = AwsSigV4Signer.sha256Hex(payload)
        val signed = AwsSigV4Signer.sign(
            method = "PUT",
            canonicalUriPath = "/test\$file.text",
            queryParams = emptyList(),
            headersToSign = mapOf(
                "host" to "examplebucket.s3.amazonaws.com",
                "date" to "Fri, 24 May 2013 00:00:00 GMT",
                "x-amz-storage-class" to "REDUCED_REDUNDANCY"
            ),
            payloadHashHex = payloadHash,
            credentials = awsExampleCredentials,
            region = "us-east-1",
            timestampUtc = awsExampleTimestamp
        )
        assertEquals(
            "98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd",
            signed.signature
        )
    }

    @Test
    fun matchesOfficialAwsGetBucketLifecycleVector() {
        val signed = AwsSigV4Signer.sign(
            method = "GET",
            canonicalUriPath = "/",
            queryParams = listOf("lifecycle" to ""),
            headersToSign = mapOf("host" to "examplebucket.s3.amazonaws.com"),
            payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
            credentials = awsExampleCredentials,
            region = "us-east-1",
            timestampUtc = awsExampleTimestamp
        )
        assertEquals(
            "fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543",
            signed.signature
        )
    }

    @Test
    fun rangeAndConditionalWriteHeadersAreNeverSigned() {
        val signed = AwsSigV4Signer.sign(
            method = "GET",
            canonicalUriPath = "/bucket/blobs/ab/abc.enc",
            queryParams = emptyList(),
            headersToSign = mapOf(
                "host" to "127.0.0.1:9000",
                "Range" to "bytes=0-1023",
                "If-Match" to "\"etag\"",
                "If-None-Match" to "*"
            ),
            payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
            credentials = awsExampleCredentials,
            region = "us-east-1",
            timestampUtc = awsExampleTimestamp
        )
        assertFalse(signed.signedHeaders.contains("range"))
        assertFalse(signed.signedHeaders.contains("if-match"))
        assertFalse(signed.signedHeaders.contains("if-none-match"))
        assertTrue(signed.signedHeaders.contains("host"))
    }

    @Test
    fun providerPresetsAndUrlBuilderMatchBlueprint() {
        val creds = StorageCredentials("id", "secret")

        val r2 = ProviderPresets.cloudflareR2("acct123", "my-vault", creds)
        assertEquals(ProviderPreset.CLOUDFLARE_R2, r2.preset)
        assertEquals("auto", r2.region)
        assertEquals(AddressingStyle.PATH_STYLE, r2.addressingStyle)
        val r2Url = S3UrlBuilder.buildUrl(r2, "blobs/ab/0123.enc")
        assertEquals("https://acct123.r2.cloudflarestorage.com/my-vault/blobs/ab/0123.enc", r2Url.fullUrl)
        assertEquals("acct123.r2.cloudflarestorage.com", r2Url.hostHeader)

        val s3 = ProviderPresets.awsS3("eu-west-1", "my-vault", creds)
        val s3Url = S3UrlBuilder.buildUrl(s3, "vault.json")
        assertEquals("https://my-vault.s3.eu-west-1.amazonaws.com/vault.json", s3Url.fullUrl)
        assertEquals("my-vault.s3.eu-west-1.amazonaws.com", s3Url.hostHeader)

        val b2 = ProviderPresets.backblazeB2("https://s3.eu-central-003.backblazeb2.com", "my-vault", creds)
        assertEquals("eu-central-003", b2.region)

        val minio = ProviderPresets.customS3("http://127.0.0.1:9000", "test-bucket", credentials = creds)
        val minioUrl = S3UrlBuilder.buildUrl(minio, "blobs/aa/11.enc")
        assertEquals("http://127.0.0.1:9000/test-bucket/blobs/aa/11.enc", minioUrl.fullUrl)
        assertEquals("127.0.0.1:9000", minioUrl.hostHeader)
    }
}
