import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

class PaginationFixture {
    public static void main(String[] args) throws IOException {
        if (args.length == 3 && args[0].equals("--from-source")) {
            packSource(Path.of(args[1]), Path.of(args[2]));
            return;
        }
        if (args.length < 3 || !(args[1].equals("ltr") || args[1].equals("rtl"))) {
            throw new IllegalArgumentException("Usage: java tools/PaginationFixture.java OUTPUT.epub ltr|rtl PARAGRAPHS [PARAGRAPHS ...]");
        }
        int[] counts = new int[args.length - 2];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = Integer.parseInt(args[i + 2]);
            if (counts[i] < 1 || counts[i] > 10000) {
                throw new IllegalArgumentException("Paragraph counts must be between 1 and 10000");
            }
        }
        try (var zip = new ZipOutputStream(Files.newOutputStream(Path.of(args[0]), StandardOpenOption.CREATE_NEW))) {
            writeFixture(zip, args[1], counts);
        }
    }

    private static void writeFixture(ZipOutputStream zip, String direction, int[] counts) throws IOException {
        writeMimetype(zip);
        entry(zip, "META-INF/container.xml", """
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="EPUB/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
            """);

        writeChapters(zip, direction, counts);
    }

    private static void packSource(Path sourceArchive, Path destination) throws IOException {
        try (var source = new ZipFile(sourceArchive.toFile())) {
            String mimetype = source.stream().map(ZipEntry::getName)
                .filter(name -> name.endsWith("/src/mimetype")).findFirst().orElseThrow();
            String root = mimetype.substring(0, mimetype.length() - "mimetype".length());
            try (var output = new ZipOutputStream(Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW))) {
                writeMimetype(output);
                var entries = source.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith(root) || name.equals(mimetype)) continue;
                    output.putNextEntry(new ZipEntry(name.substring(root.length())));
                    try (var input = source.getInputStream(entry)) {
                        input.transferTo(output);
                    }
                    output.closeEntry();
                }
            }
        }
    }

    private static void writeMimetype(ZipOutputStream zip) throws IOException {
        byte[] mime = "application/epub+zip".getBytes(StandardCharsets.UTF_8);
        var crc = new CRC32();
        crc.update(mime);
        var mimetype = new ZipEntry("mimetype");
        mimetype.setMethod(ZipEntry.STORED);
        mimetype.setSize(mime.length);
        mimetype.setCrc(crc.getValue());
        zip.putNextEntry(mimetype);
        zip.write(mime);
        zip.closeEntry();
    }

    private static void writeChapters(ZipOutputStream zip, String direction, int[] counts) throws IOException {
        boolean rtl = direction.equals("rtl");
        String language = rtl ? "ar" : "en";
        String line = rtl
            ? "\u0627\u0644\u0642\u0631\u0627\u0621\u0629 \u0627\u0644\u064a\u0648\u0645 "
            : "A reader walks past the library and stops to look through the open door. ";
        var manifest = new StringBuilder("<item id='nav' href='nav.xhtml' properties='nav' media-type='application/xhtml+xml'/>");
        var spine = new StringBuilder();
        var toc = new StringBuilder();
        for (int index = 0; index < counts.length; index++) {
            int part = index + 1;
            manifest.append("<item id='part%d' href='part%d.xhtml' media-type='application/xhtml+xml'/>".formatted(part, part));
            spine.append("<itemref idref='part%d'/>".formatted(part));
            toc.append("<li><a href='part%d.xhtml'>Part %d</a><ol><li><a href='part%d.xhtml#middle'>Midpoint %d</a></li></ol></li>"
                .formatted(part, part, part, part));
            var body = new StringBuilder("<h1>Part %d</h1>".formatted(part));
            for (int paragraph = 1; paragraph <= counts[index]; paragraph++) {
                String anchor = paragraph == (counts[index] + 1) / 2 ? " id='middle'" : "";
                body.append("<p%s>%d.%d %s</p>".formatted(anchor, part, paragraph, line.repeat(4)));
            }
            entry(zip, "EPUB/part%d.xhtml".formatted(part), """
                <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="%s" dir="%s">
                  <head><title>Part %d</title></head><body>%s</body>
                </html>
                """.formatted(language, direction, part, body));
        }
        entry(zip, "EPUB/nav.xhtml", """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <head><title>Contents</title></head><body><nav epub:type="toc"><ol>%s</ol></nav></body>
            </html>
            """.formatted(toc));
        entry(zip, "EPUB/book.opf", """
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="book">urn:kana:phase-one:%s</dc:identifier><dc:title>Kana Phase One %s</dc:title>
                <dc:language>%s</dc:language><meta property="dcterms:modified">2026-11-28T00:00:00Z</meta>
              </metadata>
              <manifest>%s</manifest><spine page-progression-direction="%s">%s</spine>
            </package>
            """.formatted(direction, direction, language, manifest, direction, spine));
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
