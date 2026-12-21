package com.calebms.ciphersilo.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class S3XmlParserTest {

    @Test
    fun parsesListObjectsV2Response() {
        val xml = """
            <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
              <Name>test-bucket</Name>
              <IsTruncated>true</IsTruncated>
              <NextContinuationToken>tok-123</NextContinuationToken>
              <Contents>
                <Key>blobs/aa/1.enc</Key>
                <LastModified>2026-12-21T10:00:00.000Z</LastModified>
                <ETag>"etag-abc"</ETag>
                <Size>4096</Size>
              </Contents>
            </ListBucketResult>
        """.trimIndent()

        val page = S3XmlParser.parseListObjectsV2(xml)
        assertTrue(page.isTruncated)
        assertEquals("tok-123", page.nextContinuationToken)
        assertEquals(1, page.objects.size)
        assertEquals("blobs/aa/1.enc", page.objects[0].key)
        assertEquals(4096L, page.objects[0].contentLength)
        assertEquals("etag-abc", page.objects[0].etag)
    }

    @Test
    fun parsesCommonS3ErrorCodes() {
        val sigMismatch = "<Error><Code>SignatureDoesNotMatch</Code><Message>Bad sig</Message></Error>"
        assertEquals("SignatureDoesNotMatch" to "Bad sig", S3XmlParser.parseError(sigMismatch))

        val regionMismatch = "<Error><Code>AuthorizationHeaderMalformed</Code><Message>Wrong region</Message></Error>"
        assertEquals("AuthorizationHeaderMalformed" to "Wrong region", S3XmlParser.parseError(regionMismatch))

        val missingBucket = "<Error><Code>NoSuchBucket</Code><Message>No bucket</Message></Error>"
        assertEquals("NoSuchBucket" to "No bucket", S3XmlParser.parseError(missingBucket))
    }

    @Test
    fun parsesMultipartAndDeleteResponses() {
        val initXml = "<InitiateMultipartUploadResult><UploadId>up-99</UploadId></InitiateMultipartUploadResult>"
        assertEquals("up-99", S3XmlParser.parseInitiateMultipartUpload(initXml))

        val completeXml = "<CompleteMultipartUploadResult><ETag>\"done-etag\"</ETag></CompleteMultipartUploadResult>"
        assertEquals("done-etag", S3XmlParser.parseCompleteMultipartUpload(completeXml))

        val deleteXml = "<DeleteResult><Deleted><Key>blobs/01/a.enc</Key></Deleted><Deleted><Key>blobs/02/b.enc</Key></Deleted></DeleteResult>"
        assertEquals(listOf("blobs/01/a.enc", "blobs/02/b.enc"), S3XmlParser.parseDeleteResult(deleteXml))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctypeXxePayloadInListObjects() {
        val xxe = """
            <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <ListBucketResult><Contents><Key>&xxe;</Key></Contents></ListBucketResult>
        """.trimIndent()
        S3XmlParser.parseListObjectsV2(xxe)
    }

    @Test
    fun parseErrorReturnsNullPairOnXxePayload() {
        val xxe = "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><Error><Code>&xxe;</Code></Error>"
        val (code, msg) = S3XmlParser.parseError(xxe)
        assertNull(code)
        assertNull(msg)
        assertFalse(code == "xxe")
    }
}
