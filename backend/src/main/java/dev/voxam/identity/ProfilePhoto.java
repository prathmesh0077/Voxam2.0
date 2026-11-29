package dev.voxam.identity;

import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;

import static dev.voxam.Api.bad;

final class ProfilePhoto {
    private static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_DIMENSION = 4096;
    private static final int OUTPUT_SIZE = 256;
    private static final Set<String> FORMATS = Set.of("png", "jpeg", "webp");

    private ProfilePhoto() {}

    static byte[] normalize(MultipartFile photo) throws IOException {
        if (photo.isEmpty() || photo.getSize() > MAX_BYTES) {
            throw bad("Choose a PNG, JPG, or WebP photo up to 5 MB.");
        }
        BufferedImage image = decode(photo);
        int side = Math.min(image.getWidth(), image.getHeight());
        int x = (image.getWidth() - side) / 2;
        int y = (image.getHeight() - side) / 2;
        var square = new BufferedImage(OUTPUT_SIZE, OUTPUT_SIZE, BufferedImage.TYPE_INT_ARGB);
        var graphics = square.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(image, 0, 0, OUTPUT_SIZE, OUTPUT_SIZE, x, y, x + side, y + side, null);
        } finally {
            graphics.dispose();
        }
        var output = new ByteArrayOutputStream();
        if (!ImageIO.write(square, "png", output)) throw new IOException("Profile photo encoder unavailable");
        return output.toByteArray();
    }

    private static BufferedImage decode(MultipartFile photo) {
        try (var bytes = photo.getInputStream(); var stream = new MemoryCacheImageInputStream(bytes)) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw bad("Choose a valid PNG, JPG, or WebP photo.");
            var reader = readers.next();
            try {
                if (!FORMATS.contains(reader.getFormatName().toLowerCase(Locale.ROOT))) {
                    throw bad("Choose a valid PNG, JPG, or WebP photo.");
                }
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
                    throw bad("Choose a photo no larger than 4096 × 4096 pixels.");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException e) {
            throw bad("This photo could not be read. Choose another image.");
        }
    }
}
