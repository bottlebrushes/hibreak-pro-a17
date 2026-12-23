package local.eink.shade;

import android.net.Uri;
import android.text.Html;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Turns an EPUB into the plain text the reading lock screen shows. */
final class BookImport {
    static final class Book {
        final String title, text;
        Book(String title, String text) { this.title = title; this.text = text; }
    }

    private BookImport() {}

    static boolean isZip(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return in.read() == 'P' && in.read() == 'K'; }
    }

    /** Chapters in reading order. @throws IOException with a message for the owner */
    static Book epub(File f) throws IOException {
        try (ZipFile z = new ZipFile(f)) {
            String opfPath = find(read(z, "META-INF/container.xml"), "full-path\\s*=\\s*[\"']([^\"']+)");
            String opf = opfPath == null ? null : read(z, opfPath);
            if (opf == null) throw new IOException("This isn't an EPUB book");
            String locked = read(z, "META-INF/encryption.xml");
            String dir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
            Map<String, String> files = new HashMap<>();
            for (Matcher m = Pattern.compile("<(?:\\w+:)?item\\s[^>]*>").matcher(opf); m.find(); ) {
                String type = attr(m.group(), "media-type"), href = attr(m.group(), "href");
                if (href != null && type != null && type.contains("html"))
                    files.put(attr(m.group(), "id"), new File("/" + dir, Uri.decode(href)).toPath().normalize().toString().substring(1));
            }
            StringBuilder out = new StringBuilder();
            for (Matcher m = Pattern.compile("<(?:\\w+:)?itemref\\s[^>]*>").matcher(opf); m.find(); ) {
                String path = files.get(attr(m.group(), "idref"));
                if (path == null || "no".equals(attr(m.group(), "linear"))) continue;
                if (locked != null && Uri.decode(locked).contains("\"" + path + "\"")) throw new IOException("This book is copy-protected");
                String html = read(z, path);
                String text = html == null ? "" : text(html);
                if (!text.isEmpty()) out.append(out.length() == 0 ? "" : "\n\n\n").append(text);
            }
            if (out.length() == 0) throw new IOException("This book has no text");
            String title = find(opf, "<dc:title[^>]*>([^<]*)<");
            return new Book(title == null ? "" : text(title), out.toString());
        }
    }

    private static String text(String html) {
        String body = html.replaceAll("(?is)<(head|script|style)\\b.*?</\\1>", "").replaceFirst("(?s)^\\s*<\\?xml.*?\\?>", "");
        return Html.fromHtml(body, Html.FROM_HTML_MODE_LEGACY).toString().replace("\uFFFC", "").replace('\u00A0', ' ')
                .replaceAll("[ \\t]*\\n[ \\t]*", "\n").replaceAll("\\n{3,}", "\n\n").trim()
                // a line break inside a paragraph (verse): the space keeps LockStyles.bookText from joining the lines
                .replaceAll("(?<!\\n)\\n(?!\\n)", "\n ");
    }

    private static String read(ZipFile z, String name) throws IOException {
        ZipEntry e = z.getEntry(name);
        if (e == null) return null;
        try (InputStream in = z.getInputStream(e)) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
    }

    private static String attr(String tag, String name) { return find(tag, "\\s" + name + "\\s*=\\s*[\"']([^\"']*)"); }

    private static String find(String s, String regex) {
        if (s == null) return null;
        Matcher m = Pattern.compile(regex).matcher(s);
        return m.find() ? m.group(1) : null;
    }
}
