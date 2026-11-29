package ai.civicresolve.backend.assistant;

import org.springframework.core.io.ClassPathResource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Exact, versioned public wording. An unknown or stale entry always stays local. */
final class ApprovedVariantCatalog {
    record Variant(String version, String language, String canonical, String alternative) { }

    private final Map<String, Variant> variants;

    ApprovedVariantCatalog() { variants = load(); }

    private static Map<String, Variant> load() {
        Map<String, Variant> loaded = new HashMap<>();
        Map<String, String[]> knowledge = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ClassPathResource("assistant/knowledge.tsv").getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split("\\|", -1);
                if (fields.length != 10 || knowledge.putIfAbsent(fields[0], fields) != null) {
                    throw new IllegalArgumentException("Invalid assistant knowledge catalog");
                }
            }
        } catch (Exception ignored) {
            return Map.of();
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ClassPathResource("assistant/approved_variants.tsv").getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split("\\|", -1);
                if (fields.length != 5 || fields[0].isBlank() || fields[1].isBlank()
                        || !(fields[2].equals("en") || fields[2].equals("hi"))
                        || fields[3].isBlank() || fields[4].isBlank() || loaded.containsKey(fields[0])) {
                    throw new IllegalArgumentException("Invalid approved variant catalog");
                }
                String[] entry = knowledge.get(fields[0]);
                if (entry == null || !entry[2].equals(fields[1]) || !entry[4].equals("PUBLIC")
                        || !entry[6].equals(fields[2]) || !entry[8].equals(fields[3])) {
                    throw new IllegalArgumentException("Stale or non-public approved variant");
                }
                loaded.put(fields[0], new Variant(fields[1], fields[2], fields[3], fields[4]));
            }
            return Map.copyOf(loaded);
        } catch (Exception ignored) {
            // Optional generation fails closed; the deterministic assistant remains usable.
            return Map.of();
        }
    }

    Variant find(String id, String canonical, String language) {
        Variant variant = variants.get(id);
        return variant != null && variant.language().equals(language) && variant.canonical().equals(canonical)
                && !variant.alternative().equals(canonical) ? variant : null;
    }
}
