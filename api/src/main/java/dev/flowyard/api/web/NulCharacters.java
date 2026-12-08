package dev.flowyard.api.web;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Finds U+0000 in JSON documents. PostgreSQL's jsonb (and text) cannot store it, so a document containing one has
 * to be rejected before it reaches the database instead of failing the insert.
 */
public final class NulCharacters {

    private NulCharacters() {
    }

    /** Paths of the strings and objects (for field names) below {@code root} that contain U+0000. */
    public static List<String> find(JsonNode root, String rootPath) {
        List<String> paths = new ArrayList<>();
        walk(root, rootPath, paths);
        return paths;
    }

    private static void walk(JsonNode node, String path, List<String> paths) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            if (node.textValue().indexOf('\0') >= 0) {
                paths.add(path);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                walk(node.get(i), path + "[" + i + "]", paths);
            }
        } else if (node.isObject()) {
            boolean badName = false;
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> field = it.next();
                if (field.getKey().indexOf('\0') >= 0) {
                    badName = true;
                } else {
                    walk(field.getValue(), path.isEmpty() ? field.getKey() : path + "." + field.getKey(), paths);
                }
            }
            if (badName) {
                paths.add(path);
            }
        }
    }
}
