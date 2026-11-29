package com.haloticket.media_service.service;

import com.haloticket.media_service.dto.request.PresignUploadRequest;
import com.haloticket.media_service.dto.response.MediaInspectResponse;
import com.haloticket.media_service.dto.response.PresignUploadResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaPresignAndInspectTest {

    private S3Client s3Client;
    private S3Presigner presigner;
    private S3StorageService service;

    @BeforeEach
    void setUp() {
        s3Client = mock(S3Client.class);
        presigner = S3Presigner.builder()
                .region(Region.AP_SOUTHEAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test-access-key", "test-secret-key")))
                .build();
        @SuppressWarnings("unchecked")
        ObjectProvider<S3Presigner> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(presigner);

        service = new S3StorageService(s3Client, provider);
        ReflectionTestUtils.setField(service, "bucketName", "haloticket-test");
        ReflectionTestUtils.setField(service, "region", "ap-southeast-1");
        ReflectionTestUtils.setField(service, "endpoint", "");
    }

    @Test
    void presignGeneratesSafeKeyAndRejectsInvalidTypesOrSizes() {
        PresignUploadResponse res = service.generatePresignedUpload(
                new PresignUploadRequest("reviews", "image/png", 1024L));

        assertThat(res.objectKey()).startsWith("reviews/").endsWith(".png");
        assertThat(res.uploadUrl()).contains("haloticket-test").contains("X-Amz-Signature=");
        assertThat(res.publicUrl()).contains("https://haloticket-test.s3.ap-southeast-1.amazonaws.com/");
        assertThat(res.requiredHeaders()).containsEntry("Content-Type", "image/png");
        assertThat(res.expiresInSeconds()).isEqualTo(600L);

        assertThatThrownBy(() -> service.generatePresignedUpload(
                new PresignUploadRequest("reviews", "image/svg+xml", 128L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generatePresignedUpload(
                new PresignUploadRequest("reviews", "image/jpeg", 6_000_000L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void inspectVerifiesRealPngAndRejectsSpoofedHtmlPayload() throws Exception {
        BufferedImage img = new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);
        byte[] pngBytes = pngOut.toByteArray();

        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength((long) pngBytes.length).build());
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) pngBytes.length).build(),
                        AbortableInputStream.create(new ByteArrayInputStream(pngBytes))));

        MediaInspectResponse valid = service.inspectObject("reviews/valid.png");
        assertThat(valid.exists()).isTrue();
        assertThat(valid.validImage()).isTrue();
        assertThat(valid.detectedMimeType()).isEqualTo("image/png");
        assertThat(valid.width()).isEqualTo(12);
        assertThat(valid.height()).isEqualTo(8);

        byte[] htmlBytes = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength((long) htmlBytes.length).build());
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) htmlBytes.length).build(),
                        AbortableInputStream.create(new ByteArrayInputStream(htmlBytes))));

        MediaInspectResponse spoofed = service.inspectObject("reviews/spoofed.png");
        assertThat(spoofed.exists()).isTrue();
        assertThat(spoofed.validImage()).isFalse();
        assertThat(spoofed.detectedMimeType()).isNull();

        when(s3Client.headObject(any(HeadObjectRequest.class))).thenThrow(NoSuchKeyException.builder().message("missing").build());
        MediaInspectResponse missing = service.inspectObject("reviews/missing.png");
        assertThat(missing.exists()).isFalse();
        assertThat(missing.validImage()).isFalse();
    }
}
