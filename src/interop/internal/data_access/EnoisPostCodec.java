package internal.data_access;

import application.protocol.HttpRequest;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class EnoisPostCodec {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls()
            .setStrictness(Strictness.STRICT).create();
    private static final Set<String> TOPICS = Set.of("TECNOLOGIA", "ENGENHARIA", "DESIGN", "PRODUTO", "LIDERANCA",
            "CARREIRA", "FREELANCE", "OUTROS", "GAMES", "ART", "MUSIC", "EDUCACAO", "CIENCIA", "EMPREENDER",
            "FINANCAS", "MARKETING", "RH", "DADOS", "FUN", "QUALIDADE_VIDA", "SAUDE", "VIAGEM", "COMIDA",
            "ESPORTES", "CINEMA", "LIVROS", "FOTOGRAFIA", "CASA", "PETS", "PARENTALIDADE", "RELACIONAMENTOS",
            "MODA", "POLITICA", "RELIGIAO", "DESABAFO", "MEIO_AMBIENTE", "ANIMAIS", "CULINARIA", "JARDINAGEM",
            "ARTESANATO", "HISTORIA", "FILOSOFIA", "IDIOMAS");
    private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\u061C\\u00AD\\uFEFF]");
    private static final Pattern COMBINING = Pattern.compile("(\\p{M}{5})\\p{M}+");
    private static final Pattern REPEATED = Pattern.compile("((.)\\2{11})\\2+");

    private EnoisPostCodec() {}

    public static Input input(HttpRequest request) {
        if (!request.getBody().isValidUtf8()) return null;
        try { return JSON.fromJson(request.getBody().toStringUtf8(), Input.class); }
        catch (RuntimeException failure) { return null; }
    }

    public static String clean(String text) {
        String visible = INVISIBLE.matcher(text.trim()).replaceAll("");
        return REPEATED.matcher(COMBINING.matcher(visible).replaceAll("$1")).replaceAll("$1");
    }

    public static String duplicateKey(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    public static boolean minor(LocalDate birthDate) {
        return Period.between(birthDate, LocalDate.now(ZoneId.of("America/Sao_Paulo"))).getYears() < 18;
    }

    public static boolean validTopic(String value) { return TOPICS.contains(value); }

    public static String json(Object response) { return JSON.toJson(response); }

    public record Input(String type, String content, String pageHtml, String articleBody, List<String> tags,
                        List<String> mediaIds, String communityId, List<String> mentionedUserIds, String topic,
                        String channelId, String website, Boolean mediaSpoiler, List<String> pollOptions,
                        Boolean pollMultipleChoice, String pollEndsAt) {
        public String text() { return content == null ? "" : content.trim(); }
        public String category() { return topic == null ? "" : topic.trim().toUpperCase(Locale.ROOT); }
        public String postType() { return type == null ? "" : type; }
        public boolean trapped() { return website != null && !website.isBlank(); }
        public List<String> cleanTags() {
            if (tags == null) return List.of();
            return tags.stream().filter(tag -> tag != null && !tag.isBlank()).map(String::trim).distinct().toList();
        }
        public int tagCount() { return cleanTags().size(); }
        public boolean tagTooLong() { return cleanTags().stream().anyMatch(tag -> tag.length() > 255); }
        public boolean publicText() {
            return "INSIGHT".equals(type) && empty(pageHtml) && empty(articleBody) && empty(mediaIds) && empty(communityId)
                    && empty(mentionedUserIds) && empty(channelId) && empty(pollOptions) && empty(pollEndsAt)
                    && !Boolean.TRUE.equals(pollMultipleChoice) && !Boolean.TRUE.equals(mediaSpoiler);
        }
        public String hash() { return DataCodec.hash(json(this)); }

        private static boolean empty(String value) { return value == null || value.isBlank(); }
        private static boolean empty(List<String> value) { return value == null || value.isEmpty(); }
    }

    public static Map<String, Object> view(String id, String author, String username, String name, String avatar,
                                           List<String> badges, String frame, String headline, String content,
                                           String topic, List<String> tags, String created, String edited, String expires,
                                           Map<String, Integer> counters, String reaction, Map<String, Long> reactionSummary,
                                           boolean reposted) {
        var post = new LinkedHashMap<String, Object>();
        post.put("id", id);
        post.put("authorId", author);
        post.put("authorUsername", username);
        post.put("authorName", name);
        post.put("authorAvatar", avatar);
        post.put("authorBadge", badges.isEmpty() ? null : badges.getFirst());
        post.put("authorBadges", badges);
        post.put("authorAvatarFrame", frame);
        post.put("authorHeadline", headline);
        post.put("type", "INSIGHT");
        post.put("content", content);
        post.put("topic", topic);
        post.put("tags", tags);
        post.put("createdAt", created);
        post.put("editedAt", edited);
        post.put("expiresAt", expires);
        post.put("counters", counters);
        post.put("currentUserReaction", reaction);
        post.put("reactionSummary", reactionSummary);
        post.put("currentUserReposted", reposted);
        post.put("authorIdentity", "SOCIAL");
        post.put("resolved", false);
        post.put("mediaSpoiler", false);
        post.put("authorHumanityVerified", false);
        post.put("repostWithOpinion", false);
        for (String empty : List.of("media", "mediaIds", "repostOfMediaIds", "communityNotes")) post.put(empty, List.of());
        for (String absent : List.of("pageHtml", "articleBody", "communityId", "community", "authorStyle",
                "authorContributor", "repostOf", "repostOfAuthor", "repostOfContent", "repostOfAvatar", "poll",
                "myNote", "acceptedCommentId", "repostedBy")) post.put(absent, null);
        return post;
    }
}
