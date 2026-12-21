package io.github.storeclean.weather;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

/** Offline proposal generator for two verified Booleans; never writes the live app file. */
public final class WeatherPreferences {
    private static final String VIDEO = "agree_to_have_video";
    private static final String PROMOTION = "agree_to_have_information";
    private static final String WARNING = "abrupt_weather_warning_key";
    private static final String[] TARGETS = {VIDEO, PROMOTION};
    private static final Pattern VALUE = Pattern.compile("(\\bvalue\\s*=\\s*)(['\"])(true|false)\\2");
    private static final int PREF_LIMIT = 1024 * 1024;

    private WeatherPreferences() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "self-test".equals(args[0])) {
            selfTest();
            return;
        }
        if (args.length == 2 && "verify-apk".equals(args[0])) {
            verifyApk(Paths.get(args[1]));
            return;
        }
        if (args.length != 4 || !("lock".equals(args[0]) || "restore".equals(args[0]))) {
            throw new IllegalArgumentException("Expected lock/restore INPUT STATE PROPOSAL, verify-apk APK, or self-test");
        }
        Path input = Paths.get(args[1]);
        Path state = Paths.get(args[2]);
        Path proposal = Paths.get(args[3]);
        String xml = read(input);
        Map<String, String> original = values(xml);
        String result;
        if ("restore".equals(args[0])) {
            result = rewrite(xml, restoreValues(original, read(state)));
        } else {
            // Validate the proposal before creating rollback state. A rejected input must not
            // establish the baseline used to restore a later, successful operation.
            result = rewrite(xml, lockedValues());
            if (Files.exists(state)) {
                decodeBackup(read(state));
            } else if (!xml.equals(result)) {
                Files.write(state, backup(original).getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            }
        }
        if (xml.equals(result)) {
            System.out.println("unchanged");
        } else {
            Files.write(proposal, result.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            System.out.println("ready");
        }
    }

    private static void verifyApk(Path path) throws IOException {
        try (ZipFile apk = new ZipFile(path.toFile())) {
            ZipEntry aot = apk.getEntry("lib/arm64-v8a/libapp.so");
            if (aot == null || aot.getSize() <= 0 || aot.getSize() > 48L * PREF_LIMIT) {
                throw new IOException("Missing or unexpected Flutter payload");
            }
            try (InputStream stream = apk.getInputStream(aot);
                    ByteArrayOutputStream data = new ByteArrayOutputStream((int) aot.getSize())) {
                byte[] buffer = new byte[64 * 1024];
                int size;
                while ((size = stream.read(buffer)) != -1) {
                    if (data.size() + size > 48 * PREF_LIMIT) {
                        throw new IOException("Flutter payload exceeded its limit");
                    }
                    data.write(buffer, 0, size);
                }
                String strings = new String(data.toByteArray(), StandardCharsets.ISO_8859_1);
                if (!strings.contains(VIDEO) || !strings.contains(PROMOTION)
                        || !strings.contains("com.miui.weather2.information")) {
                    throw new IOException("Weather preference contract not found in this installed APK");
                }
            }
        }
    }

    private static String read(Path path) throws IOException {
        if (Files.size(path) > PREF_LIMIT) {
            throw new IOException("Preference or state exceeds size limit");
        }
        try (InputStream input = Files.newInputStream(path);
                ByteArrayOutputStream data = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > PREF_LIMIT - data.size()) {
                    throw new IOException("Preference or state exceeds size limit");
                }
                data.write(buffer, 0, count);
            }
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data.toByteArray())).toString();
        }
    }

    private static Map<String, String> values(String xml) throws Exception {
        if (xml.toUpperCase(Locale.ROOT).contains("<!DOCTYPE") || xml.toUpperCase(Locale.ROOT).contains("<!ENTITY")) {
            throw new IOException("Unexpected XML document declaration");
        }
        javax.xml.parsers.DocumentBuilder builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> { throw new SAXException("External entity rejected"); });
        Element root = builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
        if (!"map".equals(root.getTagName())) {
            throw new IOException("Unexpected preference root");
        }
        Map<String, String> found = new LinkedHashMap<>();
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element)) {
                continue;
            }
            Element pref = (Element) node;
            String name = pref.getAttribute("name");
            if (VIDEO.equals(name) || PROMOTION.equals(name) || WARNING.equals(name)) {
                String value = pref.getAttribute("value");
                if (!"boolean".equals(pref.getTagName()) || !("true".equals(value) || "false".equals(value))
                        || found.put(name, value) != null) {
                    throw new IOException("Ambiguous or non-Boolean weather preference: " + name);
                }
            }
        }
        if (!found.containsKey(WARNING) && !found.containsKey(VIDEO) && !found.containsKey(PROMOTION)) {
            throw new IOException("No identifying preference in the expected file");
        }
        return found;
    }

    private static String rewrite(String xml, Map<String, String> wanted) throws Exception {
        Map<String, String> before = values(xml);
        for (String key : TARGETS) {
            if (!wanted.containsKey(key)) {
                continue;
            }
            String old = before.get(key);
            String value = wanted.get(key);
            if (java.util.Objects.equals(old, value)) {
                continue;
            }
            Pattern token = Pattern.compile("<boolean\\b(?=[^<>]*\\bname\\s*=\\s*(['\"])"
                    + Pattern.quote(key) + "\\1)[^<>]*?/\\s*>");
            Matcher node = token.matcher(xml);
            if (old == null && value != null) {
                int end = xml.lastIndexOf("</map>");
                if (end < 0 || node.find()) {
                    throw new IOException("Cannot insert weather Boolean unambiguously");
                }
                xml = xml.substring(0, end) + "<boolean name=\"" + key + "\" value=\"" + value + "\"/>"
                        + xml.substring(end);
            } else {
                if (!node.find()) {
                    throw new IOException("Non-canonical Boolean encoding for " + key);
                }
                int start = node.start();
                int end = node.end();
                String element = node.group();
                if (node.find()) {
                    throw new IOException("Multiple textual matches for " + key);
                }
                Matcher encoded = VALUE.matcher(element);
                if (!encoded.find() || !old.equals(encoded.group(3))) {
                    throw new IOException("Cannot verify original Boolean for " + key);
                }
                String replacement = value == null ? "" : element.substring(0, encoded.start(3)) + value
                        + element.substring(encoded.end(3));
                xml = xml.substring(0, start) + replacement + xml.substring(end);
            }
        }
        Map<String, String> after = values(xml);
        if (!java.util.Objects.equals(before.get(WARNING), after.get(WARNING))) {
            throw new IOException("Weather warning was affected");
        }
        for (String key : TARGETS) {
            if (!java.util.Objects.equals(wanted.containsKey(key) ? wanted.get(key) : before.get(key), after.get(key))) {
                throw new IOException("Preference readback differs for " + key);
            }
        }
        return xml;
    }

    private static Map<String, String> lockedValues() {
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : TARGETS) {
            result.put(key, "false");
        }
        return result;
    }

    private static String backup(Map<String, String> original) {
        StringBuilder out = new StringBuilder();
        for (String key : TARGETS) {
            out.append(key).append('=').append(original.containsKey(key) ? original.get(key) : "absent").append('\n');
        }
        return out.toString();
    }

    private static Map<String, String> decodeBackup(String input) throws IOException {
        String[] lines = input.split("\n", -1);
        if (lines.length != TARGETS.length + 1 || !lines[TARGETS.length].isEmpty()) {
            throw new IOException("Invalid weather rollback record");
        }
        Map<String, String> original = new LinkedHashMap<>();
        for (int i = 0; i < TARGETS.length; i++) {
            String key = TARGETS[i];
            if (!lines[i].matches(Pattern.quote(key) + "=(?:true|false|absent)")) {
                throw new IOException("Invalid weather rollback value for " + key);
            }
            String value = lines[i].substring(key.length() + 1);
            original.put(key, "absent".equals(value) ? null : value);
        }
        return original;
    }

    private static Map<String, String> restoreValues(Map<String, String> current, String saved) throws IOException {
        Map<String, String> wanted = decodeBackup(saved);
        for (String key : TARGETS) {
            if (!"false".equals(current.get(key))) {
                wanted.remove(key); // Do not undo a later independent user change.
            }
        }
        return wanted;
    }

    private static void selfTest() throws Exception {
        String unchanged = "<boolean name=\"" + WARNING + "\" value=\"true\"/><string name=\"sample\">unchanged</string>";
        String input = "<map>" + unchanged + "<boolean name=\"" + VIDEO + "\" value=\"true\"/></map>";
        Map<String, String> baseline = values(input);
        String locked = rewrite(input, lockedValues());
        Map<String, String> off = values(locked);
        if (!off.equals(new LinkedHashMap<String, String>() {{
                    put(WARNING, "true"); put(VIDEO, "false"); put(PROMOTION, "false");
                }}) || !locked.contains(unchanged) || !locked.equals(rewrite(locked, lockedValues()))
                || !input.equals(rewrite(locked, restoreValues(off, backup(baseline))))) {
            throw new AssertionError("Weather lock, readback or exact rollback mismatch");
        }
        String changed = locked.replace("name=\"" + PROMOTION + "\" value=\"false\"",
                "name=\"" + PROMOTION + "\" value=\"true\"");
        if (!"true".equals(values(rewrite(changed, restoreValues(values(changed), backup(baseline)))).get(PROMOTION))) {
            throw new AssertionError("Rollback must preserve a later independent choice");
        }
        for (String invalid : new String[] {"<map/>", "<!DOCTYPE map><map/>", "<map>" + unchanged
                + "<string name=\"" + VIDEO + "\">wrong type</string></map>", input.replace("</map>",
                "<boolean name=\"" + VIDEO + "\" value=\"true\"/></map>")}) {
            try {
                rewrite(invalid, lockedValues());
                throw new AssertionError("Invalid weather preferences accepted");
            } catch (IOException expected) {
                // Structural failure leaves the input untouched.
            }
        }
        Path sample = Files.createTempDirectory("storeclean-weather-fixture-");
        Path preference = sample.resolve("prefs.xml");
        Path state = sample.resolve("state");
        Path proposal = sample.resolve("proposal");
        try {
            // A valid XML Boolean with explicit closing tag does not match the supported rewrite format.
            Files.write(preference, input.replace("\"true\"/></map>", "\"true\"></boolean></map>")
                    .getBytes(StandardCharsets.UTF_8));
            String[] args = {"lock", preference.toString(), state.toString(), proposal.toString()};
            try {
                main(args);
                throw new AssertionError("Unsupported proposal accepted");
            } catch (IOException expected) {
                if (Files.exists(state) || Files.exists(proposal)) {
                    throw new AssertionError("Rejected proposal contaminated future rollback", expected);
                }
            }
            Files.write(preference, locked.getBytes(StandardCharsets.UTF_8));
            main(args);
            if (Files.exists(state) || Files.exists(proposal)) {
                throw new AssertionError("Already-off preferences must not create rollback state");
            }
        } finally {
            Files.deleteIfExists(proposal);
            Files.deleteIfExists(state);
            Files.deleteIfExists(preference);
            Files.delete(sample);
        }
        System.out.println("PASS weather preferences: two verified keys, default insertion, exact rollback and invalid-format rejection");
    }
}
