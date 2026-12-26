package com.avium.camera.camera;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Motion photo container, in the layout Google Photos and most gallery apps read: a JPEG whose
 * XMP (APP1) segment lists the primary image and an MP4 clip, followed by the MP4 bytes.
 *
 * The JPEG stays a valid still image; viewers that do not know the format show only the still.
 * Numbers in the XMP are written with a fixed width, so the segment's size does not depend on
 * the values it contains and the offsets can be written in one pass.
 *
 * Pure Java, so the format can be checked off-device.
 */
final class MotionPhoto {

    private static final byte[] XMP_HEADER =
            "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final int NUMBER_WIDTH = 12;
    private static final Pattern ITEM = Pattern.compile("<Container:Item\\s([^>]*)/>");
    private static final Pattern ATTR = Pattern.compile("([A-Za-z:]+)=\"([^\"]*)\"");

    private MotionPhoto() {
    }

    /** Where the clip sits in a motion photo file. */
    static final class Info {
        final int jpegLength;
        final int videoOffset;
        final int videoLength;

        Info(int jpegLength, int videoOffset, int videoLength) {
            this.jpegLength = jpegLength;
            this.videoOffset = videoOffset;
            this.videoLength = videoLength;
        }
    }

    /**
     * Joins a still JPEG and an MP4 clip into one motion photo file.
     *
     * @param jpeg a complete JPEG (SOI ... EOI)
     * @param mp4 the clip, starting with an ftyp box
     * @param presentationUs the time in the clip where the still is shown, in microseconds
     * @throws IllegalArgumentException if either input is not what it should be
     */
    static byte[] build(byte[] jpeg, byte[] mp4, long presentationUs) {
        if (!isJpeg(jpeg)) {
            throw new IllegalArgumentException("Not a JPEG");
        }
        if (mp4 == null || mp4.length < 12 || !isFtyp(mp4, 0)) {
            throw new IllegalArgumentException("Not an MP4 clip");
        }
        // Placeholder pass gives the segment size; the final numbers have the same width.
        int segment = segmentLength(xmp(0, 0, 0));
        int jpegLength = jpeg.length + segment;
        byte[] xmp = xmp(jpegLength, mp4.length, presentationUs);

        byte[] out = new byte[jpegLength + mp4.length];
        // SOI, then the XMP segment, then the rest of the JPEG, then the clip.
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xD8;
        int p = 2;
        out[p++] = (byte) 0xFF;
        out[p++] = (byte) 0xE1;
        int len = 2 + XMP_HEADER.length + xmp.length;
        out[p++] = (byte) (len >> 8);
        out[p++] = (byte) len;
        System.arraycopy(XMP_HEADER, 0, out, p, XMP_HEADER.length);
        p += XMP_HEADER.length;
        System.arraycopy(xmp, 0, out, p, xmp.length);
        p += xmp.length;
        System.arraycopy(jpeg, 2, out, p, jpeg.length - 2);
        System.arraycopy(mp4, 0, out, jpegLength, mp4.length);
        return out;
    }

    /**
     * Finds the clip in a motion photo, or returns null when the file is not one.
     * Checks that the clip fits at the end of the file and begins with an ftyp box.
     */
    static Info parse(byte[] file) {
        // The file ends with the clip, so only the start (SOI) can be checked here.
        if (file == null || file.length < 4 || (file[0] & 0xFF) != 0xFF || (file[1] & 0xFF) != 0xD8) {
            return null;
        }
        String xmp = null;
        int p = 2;
        while (p + 4 <= file.length && (file[p] & 0xFF) == 0xFF) {
            int marker = file[p + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                break;
            }
            int len = ((file[p + 2] & 0xFF) << 8) | (file[p + 3] & 0xFF);
            if (len < 2 || p + 2 + len > file.length) {
                break;
            }
            if (marker == 0xE1 && startsWith(file, p + 4, XMP_HEADER)) {
                int start = p + 4 + XMP_HEADER.length;
                xmp = new String(file, start, p + 2 + len - start, StandardCharsets.UTF_8);
                break;
            }
            p += 2 + len;
        }
        if (xmp == null || !xmp.contains("GCamera:MotionPhoto=\"1\"")) {
            return null;
        }
        Matcher m = ITEM.matcher(xmp);
        while (m.find()) {
            String mime = null;
            String length = null;
            Matcher a = ATTR.matcher(m.group(1));
            while (a.find()) {
                if (a.group(1).equals("Item:Mime")) {
                    mime = a.group(2);
                } else if (a.group(1).equals("Item:Length")) {
                    length = a.group(2);
                }
            }
            if ("video/mp4".equals(mime) && length != null) {
                int videoLength;
                try {
                    videoLength = Integer.parseInt(length);
                } catch (NumberFormatException e) {
                    return null;
                }
                int offset = file.length - videoLength;
                if (videoLength < 12 || offset < 0 || !isFtyp(file, offset)) {
                    return null;
                }
                return new Info(offset, offset, videoLength);
            }
        }
        return null;
    }

    private static String xmp(long jpegLength, long videoLength, long presentationUs) {
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Avium 1.0\">\n"
                + " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "  <rdf:Description rdf:about=\"\"\n"
                + "    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n"
                + "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
                + "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n"
                + "    GCamera:MotionPhoto=\"1\"\n"
                + "    GCamera:MotionPhotoVersion=\"1\"\n"
                + "    GCamera:MotionPhotoPresentationTimestampUs=\"" + digits(presentationUs) + "\">\n"
                + "   <Container:Directory>\n"
                + "    <rdf:Seq>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">\n"
                + "      <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\""
                + " Item:Length=\"" + digits(jpegLength) + "\" Item:Padding=\"0\"/>\n"
                + "     </rdf:li>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">\n"
                + "      <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\""
                + " Item:Length=\"" + digits(videoLength) + "\" Item:Padding=\"0\"/>\n"
                + "     </rdf:li>\n"
                + "    </rdf:Seq>\n"
                + "   </Container:Directory>\n"
                + "  </rdf:Description>\n"
                + " </rdf:RDF>\n"
                + "</x:xmpmeta>";
    }

    private static byte[] xmp(int jpegLength, int videoLength, long presentationUs) {
        return xmp((long) jpegLength, (long) videoLength, presentationUs).getBytes(StandardCharsets.UTF_8);
    }

    private static int segmentLength(byte[] xmp) {
        // FF E1, the 2-byte length, the XMP header, then the XMP itself.
        return 2 + 2 + XMP_HEADER.length + xmp.length;
    }

    private static String digits(long value) {
        String s = Long.toString(value);
        if (s.length() > NUMBER_WIDTH) {
            throw new IllegalArgumentException("Value too large for the XMP field");
        }
        StringBuilder sb = new StringBuilder(NUMBER_WIDTH);
        for (int i = s.length(); i < NUMBER_WIDTH; i++) {
            sb.append('0');
        }
        return sb.append(s).toString();
    }

    private static boolean isJpeg(byte[] b) {
        return b != null && b.length > 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8
                && (b[b.length - 2] & 0xFF) == 0xFF && (b[b.length - 1] & 0xFF) == 0xD9;
    }

    private static boolean isFtyp(byte[] b, int offset) {
        return offset >= 0 && offset + 8 <= b.length
                && b[offset + 4] == 'f' && b[offset + 5] == 't' && b[offset + 6] == 'y' && b[offset + 7] == 'p';
    }

    private static boolean startsWith(byte[] b, int offset, byte[] prefix) {
        return offset >= 0 && offset + prefix.length <= b.length
                && Arrays.equals(Arrays.copyOfRange(b, offset, offset + prefix.length), prefix);
    }
}
