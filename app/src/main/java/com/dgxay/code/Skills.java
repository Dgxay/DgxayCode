package com.dgxay.code;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 技能扫描：等价于 Desktop 版 src/main/skills.js。 */
public class Skills {
    private static final int MAX_SKILL_CONTENT = 40000;
    private final DcbStore store;

    public Skills(DcbStore store) {
        this.store = store;
    }

    private File ensureSkillsDir() {
        File dir = store.getSkillsDir();
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static class Parsed {
        JSONObject meta;
        String body;
    }

    private static Parsed parseFrontmatter(String text) {
        Parsed parsed = new Parsed();
        parsed.meta = new JSONObject();
        String normalized = String.valueOf(text == null ? "" : text).replace("\r\n", "\n");
        if (!normalized.startsWith("---\n")) {
            parsed.body = normalized;
            return parsed;
        }
        int end = normalized.indexOf("\n---", 4);
        if (end == -1) {
            parsed.body = normalized;
            return parsed;
        }
        String raw = normalized.substring(4, end);
        for (String line : raw.split("\n")) {
            int idx = line.indexOf(':');
            if (idx == -1) continue;
            String key = line.substring(0, idx).trim();
            String value = line.substring(idx + 1).trim();
            if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
                if (value.length() >= 2) value = value.substring(1, value.length() - 1);
            }
            if (!key.isEmpty()) {
                try {
                    parsed.meta.put(key, value);
                } catch (Exception ignored) {
                }
            }
        }
        String body = normalized.substring(end + 4);
        while (body.startsWith("\n")) body = body.substring(1);
        parsed.body = body;
        return parsed;
    }

    private static String describe(String body) {
        StringBuilder sb = new StringBuilder();
        for (String line : String.valueOf(body == null ? "" : body).split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("#") || trimmed.startsWith("```") || trimmed.startsWith("---")) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(trimmed);
        }
        String text = sb.toString();
        return text.length() > 160 ? text.substring(0, 160) + "…" : text;
    }

    private static class Candidate {
        File file;
        String fallbackName;
    }

    private List<Candidate> candidateFiles() {
        File dir = ensureSkillsDir();
        List<Candidate> files = new ArrayList<>();
        File[] entries = dir.listFiles();
        if (entries == null) return files;
        for (File entry : entries) {
            if (entry.getName().startsWith(".")) continue;
            if (entry.isDirectory()) {
                File skillFile = new File(entry, "SKILL.md");
                if (skillFile.exists()) {
                    Candidate c = new Candidate();
                    c.file = skillFile;
                    c.fallbackName = entry.getName();
                    files.add(c);
                }
            } else if (entry.isFile() && entry.getName().toLowerCase().endsWith(".md")) {
                Candidate c = new Candidate();
                c.file = entry;
                c.fallbackName = entry.getName().substring(0, entry.getName().length() - 3);
                files.add(c);
            }
        }
        return files;
    }

    public JSONArray listSkills() {
        List<JSONObject> skills = new ArrayList<>();
        for (Candidate candidate : candidateFiles()) {
            String text;
            try {
                text = DcbStore.readText(candidate.file);
            } catch (Exception e) {
                continue;
            }
            Parsed parsed = parseFrontmatter(text);
            String name = parsed.meta.optString("name", candidate.fallbackName).trim();
            if (name.isEmpty()) continue;
            String desc = parsed.meta.optString("description", "").trim();
            if (desc.isEmpty()) desc = describe(parsed.body).trim();
            try {
                JSONObject item = new JSONObject();
                item.put("name", name);
                item.put("description", desc);
                item.put("path", candidate.file.getAbsolutePath());
                skills.add(item);
            } catch (Exception ignored) {
            }
        }
        Collections.sort(skills, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return a.optString("name").compareToIgnoreCase(b.optString("name"));
            }
        });
        JSONArray out = new JSONArray();
        for (JSONObject item : skills) out.put(item);
        return out;
    }

    public JSONObject readSkill(String name) {
        String target = String.valueOf(name == null ? "" : name).trim().toLowerCase();
        if (target.isEmpty()) return null;
        for (Candidate candidate : candidateFiles()) {
            String text;
            try {
                text = DcbStore.readText(candidate.file);
            } catch (Exception e) {
                continue;
            }
            Parsed parsed = parseFrontmatter(text);
            String skillName = parsed.meta.optString("name", candidate.fallbackName).trim();
            if (!skillName.toLowerCase().equals(target)) continue;
            String content = parsed.body.length() > MAX_SKILL_CONTENT
                    ? parsed.body.substring(0, MAX_SKILL_CONTENT) + "\n\n…（技能内容已截断）"
                    : parsed.body;
            String desc = parsed.meta.optString("description", "").trim();
            if (desc.isEmpty()) desc = describe(parsed.body).trim();
            try {
                JSONObject item = new JSONObject();
                item.put("name", skillName);
                item.put("description", desc);
                item.put("content", content);
                item.put("path", candidate.file.getAbsolutePath());
                return item;
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
