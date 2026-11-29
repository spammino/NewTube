package org.schabi.newpipe.cast;

import java.util.Locale;

/**
 * Writes the DASH manifest that lets the Chromecast play together a video-only and an audio-only
 * stream. Each of the two is a single MP4 file, of which the manifest tells where the
 * initialization data and the index are.
 */
final class CastDashManifest {

    static final String CONTENT_TYPE = "application/dash+xml";

    /** One of the two files of the manifest. */
    static final class Track {
        private final String url;
        private final String codec;
        private final int bitrate;
        private final int initStart;
        private final int initEnd;
        private final int indexStart;
        private final int indexEnd;

        /**
         * @param url        address of the file, relative to the one of the manifest
         * @param codec      e.g. "avc1.64001f" or "mp4a.40.2"
         * @param bitrate    bits per second
         * @param initStart  first byte of the initialization data
         * @param initEnd    last byte of the initialization data
         * @param indexStart first byte of the index
         * @param indexEnd   last byte of the index
         */
        Track(final String url, final String codec, final int bitrate, final int initStart,
              final int initEnd, final int indexStart, final int indexEnd) {
            this.url = url;
            this.codec = codec;
            this.bitrate = bitrate;
            this.initStart = initStart;
            this.initEnd = initEnd;
            this.indexStart = indexStart;
            this.indexEnd = indexEnd;
        }
    }

    private CastDashManifest() {
    }

    /**
     * Builds the manifest.
     *
     * @param durationSeconds length of the video
     * @param video           the video-only file
     * @param width           width of the video, or 0 or less if unknown
     * @param height          height of the video, or 0 or less if unknown
     * @param fps             frames per second, or 0 or less if unknown
     * @param audio           the audio-only file
     * @param sampleRate      sampling rate of the audio, or 0 or less if unknown
     * @param channels        number of audio channels, or 0 or less if unknown
     * @return the manifest
     */
    static String build(final long durationSeconds, final Track video, final int width,
                        final int height, final int fps, final Track audio,
                        final int sampleRate, final int channels) {
        final StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"")
                .append(" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\"")
                .append(" type=\"static\" minBufferTime=\"PT1.5S\"")
                .append(" mediaPresentationDuration=\"PT").append(durationSeconds)
                .append("S\">\n<Period>\n");

        startTrack(xml, "0", "video", video);
        appendIfKnown(xml, "width", width);
        appendIfKnown(xml, "height", height);
        appendIfKnown(xml, "frameRate", fps);
        xml.append(">\n");
        endTrack(xml, video);

        startTrack(xml, "1", "audio", audio);
        appendIfKnown(xml, "audioSamplingRate", sampleRate);
        xml.append(">\n<AudioChannelConfiguration schemeIdUri=")
                .append("\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\"")
                .append(" value=\"").append(channels > 0 ? channels : 2).append("\"/>\n");
        endTrack(xml, audio);

        return xml.append("</Period>\n</MPD>\n").toString();
    }

    private static void startTrack(final StringBuilder xml, final String id, final String type,
                                   final Track track) {
        xml.append(String.format(Locale.ROOT,
                "<AdaptationSet id=\"%s\" contentType=\"%s\" mimeType=\"%s/mp4\""
                        + " subsegmentAlignment=\"true\">\n"
                        + "<Representation id=\"%s\" codecs=\"%s\" bandwidth=\"%d\"",
                id, type, type, type, escape(track.codec), Math.max(track.bitrate, 1)));
    }

    private static void endTrack(final StringBuilder xml, final Track track) {
        xml.append("<BaseURL>").append(escape(track.url)).append("</BaseURL>\n")
                .append("<SegmentBase indexRange=\"").append(track.indexStart).append('-')
                .append(track.indexEnd).append("\">\n<Initialization range=\"")
                .append(track.initStart).append('-').append(track.initEnd)
                .append("\"/>\n</SegmentBase>\n</Representation>\n</AdaptationSet>\n");
    }

    private static void appendIfKnown(final StringBuilder xml, final String name,
                                      final int value) {
        if (value > 0) {
            xml.append(' ').append(name).append("=\"").append(value).append('"');
        }
    }

    private static String escape(final String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
