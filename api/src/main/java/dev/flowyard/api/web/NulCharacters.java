package dev.flowyard.api.web;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Finds U+0000 in JSON documents. PostgreSQL's jsonb (and text) cannot store it, so a document containing one has
 * to be rejected before it reaches the database instead of failing the insert.
 *
 * <p>Paths are kept as a stack of components and rendered only for a match, so the work is linear in the size of
 * the document: a long field name is never copied once per descendant.
 */
public final class NulCharacters {

    private NulCharacters() {
    }

    /** Whether any string or field name below {@code root} contains U+0000; stops at the first one, builds no path. */
    public static boolean contains(JsonNode root) {
        Deque<JsonNode> pending = new ArrayDeque<>();
        if (root != null) {
            pending.push(root);
        }
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (node.isTextual()) {
                if (node.textValue().indexOf('\0') >= 0) {
                    return true;
                }
            } else if (node.isArray()) {
                node.forEach(pending::push);
            } else if (node.isObject()) {
                for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                    Map.Entry<String, JsonNode> field = it.next();
                    if (field.getKey().indexOf('\0') >= 0) {
                        return true;
                    }
                    pending.push(field.getValue());
                }
            }
        }
        return false;
    }

    /** Paths of the strings and objects (for field names) below {@code root} that contain U+0000. */
    public static List<String> find(JsonNode root, String rootPath) {
        List<String> paths = new ArrayList<>();
        if (root != null && contains(root)) {
            walk(root, new ArrayList<>(List.of(rootPath)), paths);
        }
        return paths;
    }

    /** Components are the root path, then {@code ".name"} for fields and {@code "[i]"} for array elements. */
    private static String render(List<String> components) {
        StringBuilder path = new StringBuilder();
        components.forEach(path::append);
        boolean emptyRoot = components.getFirst().isEmpty();
        return emptyRoot && path.length() > 0 && path.charAt(0) == '.' ? path.substring(1) : path.toString();
    }

    private static void walk(JsonNode node, List<String> components, List<String> paths) {
        if (node.isTextual()) {
            if (node.textValue().indexOf('\0') >= 0) {
                paths.add(render(components));
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                components.add("[" + i + "]");
                walk(node.get(i), components, paths);
                components.removeLast();
            }
        } else if (node.isObject()) {
            boolean badName = false;
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> field = it.next();
                if (field.getKey().indexOf('\0') >= 0) {
                    badName = true;
                } else if (contains(field.getValue())) {
                    components.add("." + field.getKey());
                    walk(field.getValue(), components, paths);
                    components.removeLast();
                }
            }
            if (badName) {
                paths.add(render(components));
            }
        }
    }
}
