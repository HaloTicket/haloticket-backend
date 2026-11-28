package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.shared.text.VietnameseText;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Xác thực tài liệu Tiptap JSON lưu trong {@code blog_post_revisions.content_json}. Mọi thành phần không nằm trong danh sách cho phép
 * đều bị từ chối: node/mark lạ, thuộc tính lạ, HTML thô trong văn bản, URL nguy hiểm, ảnh không dùng {@code mediaId}
 * (chặn base64 và URL ngoài) và tài liệu quá giới hạn. Event card phải tham chiếu sự kiện có trong danh sách liên kết.
 */
@Component
public class BlogContentValidator {

    public static final int MAX_BYTES = 256 * 1024;
    public static final int MAX_DEPTH = 10;
    public static final int MAX_NODES = 4000;
    public static final int MAX_IMAGES = 30;
    public static final int MAX_EVENT_CARDS = 20;
    public static final int MAX_TEXT = 10_000;
    public static final int MAX_URL = 2048;
    private static final int WORDS_PER_MINUTE = 200;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HTML_TAG = Pattern.compile("<[a-zA-Z/!?][^<>]*>");
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern REL = Pattern.compile("[a-zA-Z ]{0,100}");
    private static final Set<String> SCHEMES = Set.of("http", "https", "mailto", "tel");
    private static final Set<String> NODE_KEYS = Set.of("type", "content", "attrs", "text", "marks");
    private static final Set<String> MARKS = Set.of("bold", "italic", "underline", "strike", "link");
    private static final Set<String> ALIGN = Set.of("left", "center", "right", "justify");

    private static final Set<String> TOP = Set.of("paragraph", "heading", "bulletList", "orderedList", "blockquote",
            "horizontalRule", "table", "image", "eventCard");
    private static final Set<String> INLINE = Set.of("text", "hardBreak");
    private static final Set<String> SIMPLE_BLOCKS = Set.of("paragraph", "bulletList", "orderedList");

    /** Result of a successful validation. {@code json} is the canonical string to store. */
    public record Analysis(String json, String text, int wordCount, int readingTime, Set<String> mediaIds, Set<String> eventIds) {
        public boolean isEmpty() {
            return wordCount == 0 && mediaIds.isEmpty() && eventIds.isEmpty();
        }
    }

    private static final class Ctx {
        int nodes;
        int images;
        int cards;
        final StringBuilder text = new StringBuilder();
        final Set<String> mediaIds = new LinkedHashSet<>();
        final Set<String> eventIds = new LinkedHashSet<>();
    }

    /** The empty document, used for a new draft. */
    public static Map<String, Object> emptyDoc() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("type", "doc");
        doc.put("content", new ArrayList<>());
        return doc;
    }

    /**
     * Validates a document.
     * @param content parsed JSON ({@code Map}/{@code List} tree); null means the empty document
     * @return canonical JSON plus derived text, reading time, media ids and event ids
     * @throws BlogException 422 {@code BLOG_CONTENT_INVALID} with the reason
     */
    public Analysis validate(Object content) {
        Object doc = content == null ? emptyDoc() : content;
        if (!(doc instanceof Map<?, ?> root) || !"doc".equals(root.get("type"))) throw invalid("root must be an object with type \"doc\"");
        keys(root, Set.of("type", "content"), "doc");
        Ctx ctx = new Ctx();
        for (Object child : list(root.get("content"), "doc.content")) node(child, TOP, 1, ctx);
        String json;
        try {
            json = JSON.writeValueAsString(doc);
        } catch (Exception e) {
            throw invalid("content is not serializable JSON");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw invalid("content exceeds " + MAX_BYTES + " bytes");
        String text = ctx.text.toString().trim();
        int words = text.isEmpty() ? 0 : text.split("\\s+").length;
        int minutes = words == 0 ? 0 : Math.max(1, (int) Math.ceil(words / (double) WORDS_PER_MINUTE));
        return new Analysis(json, text, words, minutes, ctx.mediaIds, ctx.eventIds);
    }

    /** Parses stored JSON back to a tree. */
    public Object parse(String json) {
        try {
            return json == null || json.isBlank() ? emptyDoc() : JSON.readValue(json, Object.class);
        } catch (Exception e) {
            throw new BlogException(HttpStatus.INTERNAL_SERVER_ERROR, "BLOG_CONTENT_CORRUPT", "stored content is not valid JSON");
        }
    }

    /** Folded lowercase text for the search column. */
    public static String searchText(String title, String excerpt, String contentText) {
        return VietnameseText.fold(String.join(" ", title == null ? "" : title, excerpt == null ? "" : excerpt,
                contentText == null ? "" : contentText));
    }

    /**
     * Public rendering view: drops event cards whose event is not publicly visible and images whose media cannot be resolved,
     * so a cancelled or private event, or an unavailable file, never leaves a broken block. The stored document is untouched.
     */
    @SuppressWarnings("unchecked")
    public Object forPublic(String json, Predicate<String> eventVisible, Predicate<String> mediaResolvable) {
        Object tree = parse(json);
        if (tree instanceof Map<?, ?> root && root.get("content") instanceof List<?> blocks) {
            List<Object> kept = new ArrayList<>();
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> m) {
                    Object attrs = m.get("attrs");
                    String type = String.valueOf(m.get("type"));
                    if (attrs instanceof Map<?, ?> a) {
                        if ("eventCard".equals(type) && !eventVisible.test(String.valueOf(a.get("eventId")))) continue;
                        if ("image".equals(type) && !mediaResolvable.test(String.valueOf(a.get("mediaId")))) continue;
                    }
                }
                kept.add(block);
            }
            ((Map<String, Object>) root).put("content", kept);
        }
        return tree;
    }

    private void node(Object raw, Set<String> allowed, int depth, Ctx ctx) {
        if (depth > MAX_DEPTH) throw invalid("nesting deeper than " + MAX_DEPTH);
        if (++ctx.nodes > MAX_NODES) throw invalid("more than " + MAX_NODES + " nodes");
        if (!(raw instanceof Map<?, ?> node)) throw invalid("node must be an object");
        keys(node, NODE_KEYS, "node");
        Object typeValue = node.get("type");
        if (!(typeValue instanceof String type) || !allowed.contains(type)) {
            throw invalid("node type " + typeValue + " is not allowed here");
        }
        if (!"text".equals(type) && node.get("marks") != null) throw invalid(type + " cannot have marks");
        Object attrs = node.get("attrs");
        switch (type) {
            case "text" -> {
                noKeys(node, "content", type);
                noAttrs(attrs, type);
                text(node.get("text"), MAX_TEXT, "text");
                marks(node.get("marks"));
                ctx.text.append((String) node.get("text"));
            }
            case "hardBreak" -> {
                noKeys(node, "content", type);
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                ctx.text.append(' ');
            }
            case "paragraph" -> {
                noKeys(node, "text", type);
                attrs(attrs, Set.of("textAlign"), type);
                align(attrs);
                children(node, INLINE, depth, ctx, false);
                ctx.text.append('\n');
            }
            case "heading" -> {
                noKeys(node, "text", type);
                attrs(attrs, Set.of("level", "textAlign"), type);
                Object level = attrs instanceof Map<?, ?> a ? a.get("level") : null;
                if (!(level instanceof Integer l) || l < 2 || l > 4) throw invalid("heading level must be 2, 3 or 4");
                align(attrs);
                children(node, INLINE, depth, ctx, false);
                ctx.text.append('\n');
            }
            case "bulletList" -> {
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                children(node, Set.of("listItem"), depth, ctx, true);
            }
            case "orderedList" -> {
                noKeys(node, "text", type);
                attrs(attrs, Set.of("start", "type"), type);
                if (attrs instanceof Map<?, ?> a) {
                    Object start = a.get("start");
                    if (start != null && (!(start instanceof Integer s) || s < 1 || s > 10_000)) throw invalid("orderedList start is out of range");
                    Object listType = a.get("type");
                    if (listType != null && !(listType instanceof String ls && Set.of("1", "a", "A", "i", "I").contains(ls))) {
                        throw invalid("orderedList type is not allowed");
                    }
                }
                children(node, Set.of("listItem"), depth, ctx, true);
            }
            case "listItem" -> {
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                children(node, SIMPLE_BLOCKS, depth, ctx, true);
            }
            case "blockquote" -> {
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                children(node, SIMPLE_BLOCKS, depth, ctx, true);
            }
            case "horizontalRule" -> {
                noKeys(node, "content", type);
                noKeys(node, "text", type);
                noAttrs(attrs, type);
            }
            case "table" -> {
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                children(node, Set.of("tableRow"), depth, ctx, true);
            }
            case "tableRow" -> {
                noKeys(node, "text", type);
                noAttrs(attrs, type);
                children(node, Set.of("tableCell", "tableHeader"), depth, ctx, true);
            }
            case "tableCell", "tableHeader" -> {
                noKeys(node, "text", type);
                attrs(attrs, Set.of("colspan", "rowspan", "colwidth", "align"), type);
                if (attrs instanceof Map<?, ?> a) {
                    for (String span : List.of("colspan", "rowspan")) {
                        Object value = a.get(span);
                        if (value != null && (!(value instanceof Integer i) || i < 1 || i > 20)) throw invalid(span + " is out of range");
                    }
                    Object widths = a.get("colwidth");
                    if (widths != null) {
                        for (Object w : list(widths, "colwidth")) {
                            if (!(w instanceof Integer i) || i < 0 || i > 5000) throw invalid("colwidth is out of range");
                        }
                    }
                    Object cellAlign = a.get("align");
                    if (cellAlign != null && !ALIGN.contains(String.valueOf(cellAlign))) {
                        throw invalid("table cell align is not allowed");
                    }
                }
                children(node, SIMPLE_BLOCKS, depth, ctx, true);
            }
            case "image" -> {
                noKeys(node, "content", type);
                noKeys(node, "text", type);
                attrs(attrs, Set.of("mediaId", "alt", "caption"), type);
                Map<?, ?> a = attrs instanceof Map<?, ?> m ? m : Map.of();
                Object mediaId = a.get("mediaId");
                if (!(mediaId instanceof String id) || !SAFE_ID.matcher(id).matches()) throw invalid("image needs a valid mediaId");
                optionalText(a.get("alt"), 300, "image alt");
                optionalText(a.get("caption"), 500, "image caption");
                if (++ctx.images > MAX_IMAGES) throw invalid("more than " + MAX_IMAGES + " images");
                ctx.mediaIds.add(id);
            }
            case "eventCard" -> {
                noKeys(node, "content", type);
                noKeys(node, "text", type);
                attrs(attrs, Set.of("eventId"), type);
                Object eventId = attrs instanceof Map<?, ?> a ? a.get("eventId") : null;
                if (!(eventId instanceof String id) || !SAFE_ID.matcher(id).matches()) throw invalid("eventCard needs a valid eventId");
                if (++ctx.cards > MAX_EVENT_CARDS) throw invalid("more than " + MAX_EVENT_CARDS + " event cards");
                ctx.eventIds.add(id);
            }
            default -> throw invalid("node type " + type + " is not supported");
        }
    }

    private void children(Map<?, ?> node, Set<String> allowed, int depth, Ctx ctx, boolean required) {
        Object content = node.get("content");
        List<?> items = list(content, node.get("type") + ".content");
        if (required && items.isEmpty()) throw invalid(node.get("type") + " must not be empty");
        for (Object child : items) node(child, allowed, depth + 1, ctx);
    }

    private void marks(Object raw) {
        if (raw == null) return;
        List<?> marks = list(raw, "marks");
        if (marks.size() > 8) throw invalid("too many marks");
        Set<String> seen = new HashSet<>();
        for (Object mark : marks) {
            if (!(mark instanceof Map<?, ?> m)) throw invalid("mark must be an object");
            keys(m, Set.of("type", "attrs"), "mark");
            if (!(m.get("type") instanceof String type) || !MARKS.contains(type)) throw invalid("mark type " + m.get("type") + " is not allowed");
            if (!seen.add(type)) throw invalid("duplicate mark " + type);
            if (type.equals("link")) {
                attrs(m.get("attrs"), Set.of("href", "target", "rel", "class", "title"), "link");
                Map<?, ?> a = m.get("attrs") instanceof Map<?, ?> am ? am : Map.of();
                safeUrl(a.get("href"));
                Object target = a.get("target");
                if (target != null && !"_blank".equals(target)) throw invalid("link target must be _blank or empty");
                Object rel = a.get("rel");
                if (rel != null && !(rel instanceof String r && REL.matcher(r).matches())) throw invalid("link rel is not allowed");
                if (a.get("class") != null) throw invalid("link class is not allowed");
                optionalText(a.get("title"), 300, "link title");
            } else {
                noAttrs(m.get("attrs"), type);
            }
        }
    }

    /** Accepts http(s), mailto and tel only; rejects control characters, whitespace tricks and markup characters. */
    static void safeUrl(Object raw) {
        if (!(raw instanceof String href) || href.isBlank() || href.length() > MAX_URL) throw invalid("link needs an href of at most " + MAX_URL + " characters");
        for (int i = 0; i < href.length(); i++) {
            char c = href.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '<' || c == '>' || c == '"' || c == '\\' || c == '`') throw invalid("link contains forbidden characters");
        }
        try {
            URI uri = new URI(href);
            String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
            if (scheme == null || !SCHEMES.contains(scheme)) throw invalid("link scheme must be http, https, mailto or tel");
            if (scheme.startsWith("http") && (uri.getHost() == null || uri.getHost().isBlank())) throw invalid("link needs a host");
        } catch (java.net.URISyntaxException e) {
            throw invalid("link is not a valid URL");
        }
    }

    /** Trims a plain-text field (title, excerpt, SEO...) and rejects overlong values, control characters and HTML. */
    public static String cleanPlain(String value, int max, String what) {
        String trimmed = value.trim();
        if (trimmed.length() > max) throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", what + " must be at most " + max + " characters");
        try {
            plain(trimmed, what);
        } catch (BlogException e) {
            throw new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_FIELD_INVALID", e.getDetail());
        }
        return trimmed;
    }

    private static void text(Object value, int max, String what) {
        if (!(value instanceof String s) || s.isEmpty() || s.length() > max) throw invalid(what + " must be 1.." + max + " characters");
        plain(s, what);
    }

    private static void optionalText(Object value, int max, String what) {
        if (value == null) return;
        if (!(value instanceof String s) || s.length() > max) throw invalid(what + " must be at most " + max + " characters");
        plain(s, what);
    }

    private static void plain(String s, String what) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\n' && c != '\t' && c != '\r') throw invalid(what + " contains control characters");
        }
        if (HTML_TAG.matcher(s).find()) throw invalid(what + " must not contain HTML");
    }

    private static void align(Object attrs) {
        if (attrs instanceof Map<?, ?> a && a.get("textAlign") != null && !ALIGN.contains(String.valueOf(a.get("textAlign")))) {
            throw invalid("textAlign is not allowed");
        }
    }

    private static void keys(Map<?, ?> map, Set<String> allowed, String what) {
        for (Object key : map.keySet()) {
            if (!(key instanceof String k) || !allowed.contains(k)) throw invalid("unknown field " + key + " on " + what);
        }
    }

    private static void noKeys(Map<?, ?> node, String key, String type) {
        if (node.get(key) != null) throw invalid(type + " cannot have " + key);
    }

    private static void noAttrs(Object attrs, String type) {
        if (attrs instanceof Map<?, ?> a && !a.isEmpty()) throw invalid(type + " takes no attributes");
        if (attrs != null && !(attrs instanceof Map<?, ?>)) throw invalid("attrs must be an object");
    }

    private static void attrs(Object attrs, Set<String> allowed, String type) {
        if (attrs == null) return;
        if (!(attrs instanceof Map<?, ?> a)) throw invalid("attrs must be an object");
        keys(a, allowed, type + ".attrs");
    }

    private static List<?> list(Object value, String what) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> l)) throw invalid(what + " must be an array");
        return l;
    }

    private static BlogException invalid(String detail) {
        return new BlogException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOG_CONTENT_INVALID", detail);
    }
}
