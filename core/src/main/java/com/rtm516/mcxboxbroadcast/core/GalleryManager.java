package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryImage;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryResponse;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryUploadResponse;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.zip.CRC32;

public class GalleryManager {
    private final HttpClient httpClient;
    private final Logger logger;
    private final SessionManager sessionManager;

    public GalleryManager(HttpClient httpClient, Logger logger, SessionManager sessionManager) {
        this.httpClient = httpClient;
        this.logger = logger;
        this.sessionManager = sessionManager;
    }

    public boolean setShowcase(File imageFile) {
        GalleryImage[] existingImages = getImages();
        if (existingImages == null) {
            // getImages logged why
            return false;
        }

        String newImageId = null;

        if (existingImages.length >= 1) {
            // Check if the image is already set as the showcase image by comparing the hash of the image data
            try {
                BufferedImage newImageData = ImageIO.read(imageFile);
                String newImageHash = getImageHash(newImageData);

                // Loop through existing images and compare hashes
                for (GalleryImage image : existingImages) {
                    BufferedImage imageData = getImage(image);
                    String imageHash = getImageHash(imageData);

                    if (newImageHash.equals(imageHash)) {
                        newImageId = image.id();
                        logger.info("Showcase image is already set, skipping upload");
                        break;
                    }

                }
            } catch (IOException e) {
                logger.failure("Failed to read the showcase image " + imageFile, e);
                return false;
            }
        }

        if (newImageId == null) {
            newImageId = uploadImage(imageFile, true);
        }

        if (newImageId == null) {
            return false;
        }

        for (GalleryImage image : existingImages) {
            if (image.id().equals(newImageId)) {
                continue;
            }
            deleteImage(image.id());
        }

        return true;
    }

    private String uploadImage(File imageFile, boolean isFeatured) {
        try {
            HttpRequest uploadImageRequest = HttpRequest.newBuilder()
                .uri(URI.create(Constants.GALLERY))
                .header("Authorization", sessionManager.minecraftToken())
                .header("content-type", "application/octet-stream")
                .header("x-ms-showcased-featured", String.valueOf(isFeatured))
                .header("x-ms-showcased-timetaken", Instant.ofEpochMilli(imageFile.lastModified()).toString())
                .POST(HttpRequest.BodyPublishers.ofFile(imageFile.toPath()))
                .build();

            HttpResponse<String> response = httpClient.send(uploadImageRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 202) {
                logger.warn("Failed to upload the showcase image: (" + response.statusCode() + ") " + response.body());
                return null;
            }

            GalleryImage image = Constants.GSON.fromJson(response.body(), GalleryUploadResponse.class).result();

            return image.id();
        } catch (JsonParseException | InterruptedException | IOException e) {
            logger.failure("Failed to upload the showcase image", e);
        }

        return null;
    }

    private void deleteImage(String imageId) {
        try {
            HttpRequest deleteImageRequest = HttpRequest.newBuilder()
                .uri(URI.create(Constants.GALLERY + "/" + imageId))
                .header("Authorization", sessionManager.minecraftToken())
                .DELETE()
                .build();

            httpClient.send(deleteImageRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException | IOException e) {
            logger.failure("Failed to delete an old showcase image", e);
        }
    }

    private GalleryImage[] getImages() {
        try {
            HttpRequest getImagesRequest = HttpRequest.newBuilder()
                .uri(URI.create(Constants.GALLERY + "/xuid/" + sessionManager.getXuid()))
                .header("Authorization", sessionManager.minecraftToken())
                .GET()
                .build();

            HttpResponse<String> response = httpClient.send(getImagesRequest, HttpResponse.BodyHandlers.ofString());
            GalleryResponse gallery = Constants.GSON.fromJson(response.body(), GalleryResponse.class);
            if (gallery == null || gallery.result() == null) {
                // The gallery answers like this when it limits the requests of an account
                logger.warn("Unable to set the showcase image, the gallery gave no answer (" + response.statusCode() + "). The account is likely rate limited");
                return null;
            }
            return gallery.result().showcasedImages();
        } catch (JsonParseException | InterruptedException | IOException e) {
            logger.failure("Unable to set the showcase image, failed to get the current images", e);
        }

        return null;
    }

    private BufferedImage getImage(GalleryImage image) {
        try {
            HttpRequest getImageRequest = HttpRequest.newBuilder()
                .uri(URI.create(image.url()))
                .header("Authorization", sessionManager.minecraftToken())
                .GET()
                .build();

            HttpResponse<byte[]> response = httpClient.send(getImageRequest, HttpResponse.BodyHandlers.ofByteArray());
            return ImageIO.read(new ByteArrayInputStream(response.body()));
        } catch (InterruptedException | IOException ignored) {
        }

        return null;
    }

    private String getImageHash(BufferedImage image) {
        if (image == null) {
            return "";
        }

        byte[] data = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();

        CRC32 digest = new CRC32();
        digest.update(data, 0, data.length);

        return String.format("%08x", digest.getValue());
    }
}
