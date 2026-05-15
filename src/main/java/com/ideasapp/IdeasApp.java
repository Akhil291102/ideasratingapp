package com.ideasapp;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpCookie;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class IdeasApp {
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    private static final Repository REPOSITORY = new Repository(Path.of("data"));
    private static final Map<String, String> SESSIONS = new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    enum Role {
        USER, REVIEWER
    }

    enum Category {
        PRODUCT("Product"),
        PROCESS("Process"),
        TECHNOLOGY("Technology"),
        PEOPLE("People"),
        OTHER("Other");

        final String label;

        Category(String label) {
            this.label = label;
        }

        static Optional<Category> from(String value) {
            for (Category category : values()) {
                if (category.name().equals(value)) {
                    return Optional.of(category);
                }
            }
            return Optional.empty();
        }
    }

    enum Status {
        SUBMITTED("Submitted"),
        UNDER_REVIEW("Under Review"),
        SELECTED("Selected"),
        REJECTED("Rejected");

        final String label;

        Status(String label) {
            this.label = label;
        }

        static Optional<Status> from(String value) {
            for (Status status : values()) {
                if (status.name().equals(value)) {
                    return Optional.of(status);
                }
            }
            return Optional.empty();
        }

        boolean editable() {
            return this == SUBMITTED || this == UNDER_REVIEW;
        }
    }

    record User(String id, String email, String passwordHash, Role role) {
    }

    static final class Idea {
        String id;
        String title;
        String description;
        Category category;
        String submitterId;
        Status status;
        Instant createdAt;
        Instant updatedAt;
        String reviewNote;
        String reviewedById;
        Instant reviewedAt;

        Idea(String id, String title, String description, Category category, String submitterId,
             Status status, Instant createdAt, Instant updatedAt, String reviewNote, String reviewedById, Instant reviewedAt) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.category = category;
            this.submitterId = submitterId;
            this.status = status;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.reviewNote = reviewNote;
            this.reviewedById = reviewedById;
            this.reviewedAt = reviewedAt;
        }
    }

    record Rating(String ideaId, String userId, int value) {
    }

    record Aggregate(double average, int count) {
        String formatted() {
            return count == 0 ? "0.0" : String.format(Locale.US, "%.1f", average);
        }
    }

    record Flash(String type, String message) {
    }

    record RequestContext(HttpExchange exchange, User user, Map<String, String> query, Flash flash) {
        String method() {
            return exchange.getRequestMethod();
        }

        String path() {
            return exchange.getRequestURI().getPath();
        }
    }

    public static void main(String[] args) throws Exception {
        REPOSITORY.load();
        REPOSITORY.seedReviewer();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", IdeasApp::handle);
        server.setExecutor(null);
        server.start();
        System.out.printf("Ideas app running at http://localhost:%d%n", PORT);
    }

    private static void handle(HttpExchange exchange) {
        try {
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            Flash flash = flashFromQuery(query);
            User user = currentUser(exchange).orElse(null);
            RequestContext ctx = new RequestContext(exchange, user, query, flash);
            route(ctx);
        } catch (Exception e) {
            e.printStackTrace();
            try {
                html(exchange, 500, layout(null, "Server error", "<h1>Something went wrong</h1><p class=\"error\">"
                        + escape(e.getMessage()) + "</p>"));
            } catch (IOException ignored) {
            }
        }
    }

    private static void route(RequestContext ctx) throws IOException {
        String path = ctx.path();
        String method = ctx.method();

        if (path.equals("/assets/style.css")) {
            css(ctx.exchange());
            return;
        }
        if (path.equals("/") && method.equals("GET")) {
            redirect(ctx.exchange(), ctx.user() == null ? "/login" : "/ideas");
            return;
        }
        if (path.equals("/register")) {
            if (method.equals("GET")) registerPage(ctx);
            else if (method.equals("POST")) register(ctx);
            else methodNotAllowed(ctx.exchange());
            return;
        }
        if (path.equals("/login")) {
            if (method.equals("GET")) loginPage(ctx);
            else if (method.equals("POST")) login(ctx);
            else methodNotAllowed(ctx.exchange());
            return;
        }
        if (path.equals("/logout") && method.equals("POST")) {
            logout(ctx);
            return;
        }

        if (ctx.user() == null) {
            if (path.startsWith("/api/")) {
                text(ctx.exchange(), 401, "Authentication required");
            } else {
                redirect(ctx.exchange(), "/login?error=" + enc("Please sign in to continue."));
            }
            return;
        }

        if (path.equals("/ideas") && method.equals("GET")) {
            ideasList(ctx);
            return;
        }
        if (path.equals("/ideas/new")) {
            if (method.equals("GET")) ideaForm(ctx, null, List.of());
            else if (method.equals("POST")) createIdea(ctx);
            else methodNotAllowed(ctx.exchange());
            return;
        }

        List<String> parts = parts(path);
        if (parts.size() >= 2 && parts.get(0).equals("ideas")) {
            String id = parts.get(1);
            if (parts.size() == 2 && method.equals("GET")) {
                ideaDetail(ctx, id);
                return;
            }
            if (parts.size() == 3 && parts.get(2).equals("edit")) {
                if (method.equals("GET")) editIdeaPage(ctx, id);
                else if (method.equals("POST")) updateIdea(ctx, id);
                else methodNotAllowed(ctx.exchange());
                return;
            }
            if (parts.size() == 3 && parts.get(2).equals("delete") && method.equals("POST")) {
                deleteIdea(ctx, id);
                return;
            }
            if (parts.size() == 3 && parts.get(2).equals("rate") && method.equals("POST")) {
                rateIdea(ctx, id);
                return;
            }
            if (parts.size() == 3 && parts.get(2).equals("unrate") && method.equals("POST")) {
                removeRating(ctx, id);
                return;
            }
            if (parts.size() == 3 && parts.get(2).equals("status") && method.equals("POST")) {
                transitionIdea(ctx, id);
                return;
            }
        }
        html(ctx.exchange(), 404, layout(ctx.user(), "Not found", "<h1>Not found</h1>"));
    }

    private static void registerPage(RequestContext ctx) throws IOException {
        String body = authShell("Create account", """
                <form method="post" action="/register" class="stack">
                    <label>Email <input name="email" type="email" required autofocus></label>
                    <label>Password <input name="password" type="password" required minlength="6"></label>
                    <button>Create account</button>
                </form>
                <p>Already registered? <a href="/login">Sign in</a>.</p>
                """, ctx.flash());
        html(ctx.exchange(), 200, layout(null, "Register", body));
    }

    private static void register(RequestContext ctx) throws IOException {
        Map<String, String> form = form(ctx.exchange());
        String email = form.getOrDefault("email", "").trim().toLowerCase(Locale.ROOT);
        String password = form.getOrDefault("password", "");
        List<String> errors = new ArrayList<>();
        if (!EMAIL_PATTERN.matcher(email).matches()) errors.add("Enter a valid email address.");
        if (password.length() < 6) errors.add("Password must be at least 6 characters.");
        if (REPOSITORY.findUserByEmail(email).isPresent()) errors.add("That email is already registered.");
        if (!errors.isEmpty()) {
            redirect(ctx.exchange(), "/register?error=" + enc(String.join(" ", errors)));
            return;
        }
        User user = new User(UUID.randomUUID().toString(), email, Passwords.hash(password), Role.USER);
        REPOSITORY.addUser(user);
        startSession(ctx.exchange(), user);
        redirect(ctx.exchange(), "/ideas?success=" + enc("Welcome. Your account is ready."));
    }

    private static void loginPage(RequestContext ctx) throws IOException {
        String body = authShell("Sign in", """
                <form method="post" action="/login" class="stack">
                    <label>Email <input name="email" type="email" required autofocus></label>
                    <label>Password <input name="password" type="password" required></label>
                    <button>Sign in</button>
                </form>
                <p>Need an account? <a href="/register">Register</a>.</p>
                <p class="hint">Reviewer seed: reviewer@example.com / reviewer123</p>
                """, ctx.flash());
        html(ctx.exchange(), 200, layout(null, "Sign in", body));
    }

    private static void login(RequestContext ctx) throws IOException {
        Map<String, String> form = form(ctx.exchange());
        String email = form.getOrDefault("email", "").trim().toLowerCase(Locale.ROOT);
        String password = form.getOrDefault("password", "");
        Optional<User> user = REPOSITORY.findUserByEmail(email);
        if (user.isEmpty() || !Passwords.verify(password, user.get().passwordHash())) {
            redirect(ctx.exchange(), "/login?error=" + enc("Invalid email or password."));
            return;
        }
        startSession(ctx.exchange(), user.get());
        redirect(ctx.exchange(), "/ideas");
    }

    private static void logout(RequestContext ctx) throws IOException {
        cookie(ctx.exchange(), "SESSION", "", 0);
        String sid = sessionId(ctx.exchange()).orElse("");
        SESSIONS.remove(sid);
        redirect(ctx.exchange(), "/login?success=" + enc("Signed out."));
    }

    private static void ideasList(RequestContext ctx) throws IOException {
        List<Idea> ideas = REPOSITORY.ideas();
        String statusFilter = ctx.query().getOrDefault("status", "");
        String categoryFilter = ctx.query().getOrDefault("category", "");
        String submitterFilter = ctx.query().getOrDefault("submitter", "all");
        String search = ctx.query().getOrDefault("q", "").trim().toLowerCase(Locale.ROOT);
        String sort = ctx.query().getOrDefault("sort", "created");
        String dir = ctx.query().getOrDefault("dir", "desc");
        int page = Math.max(1, parseInt(ctx.query().get("page"), 1));
        int pageSize = 20;

        List<Idea> filtered = ideas.stream()
                .filter(i -> statusFilter.isBlank() || i.status.name().equals(statusFilter))
                .filter(i -> categoryFilter.isBlank() || i.category.name().equals(categoryFilter))
                .filter(i -> !"mine".equals(submitterFilter) || i.submitterId.equals(ctx.user().id()))
                .filter(i -> search.isBlank() || i.title.toLowerCase(Locale.ROOT).contains(search)
                        || i.description.toLowerCase(Locale.ROOT).contains(search))
                .collect(Collectors.toCollection(ArrayList::new));

        Comparator<Idea> comparator = switch (sort) {
            case "average" -> Comparator.comparingDouble(i -> aggregate(i.id).average());
            case "count" -> Comparator.comparingInt(i -> aggregate(i.id).count());
            default -> Comparator.comparing(i -> i.createdAt);
        };
        if (!"asc".equals(dir)) comparator = comparator.reversed();
        filtered.sort(comparator.thenComparing(i -> i.title.toLowerCase(Locale.ROOT)));

        int totalPages = Math.max(1, (int) Math.ceil(filtered.size() / (double) pageSize));
        page = Math.min(page, totalPages);
        int from = Math.min((page - 1) * pageSize, filtered.size());
        int to = Math.min(from + pageSize, filtered.size());
        List<Idea> visible = filtered.subList(from, to);

        StringBuilder rows = new StringBuilder();
        for (Idea idea : visible) {
            Aggregate agg = aggregate(idea.id);
            rows.append("<tr>")
                    .append(td("<code>" + shortId(idea.id) + "</code>"))
                    .append(td("<a href=\"/ideas/" + encPath(idea.id) + "\">" + escape(idea.title) + "</a>"))
                    .append(td(escape(idea.category.label)))
                    .append(td(statusPill(idea.status)))
                    .append(td(escape(userEmail(idea.submitterId))))
                    .append(td(agg.formatted()))
                    .append(td(String.valueOf(agg.count())))
                    .append(td(escape(DATE_FORMAT.format(idea.createdAt))))
                    .append("</tr>");
        }
        if (visible.isEmpty()) {
            rows.append("<tr><td colspan=\"8\" class=\"empty\">No ideas match the current view.</td></tr>");
        }

        String body = flash(ctx.flash()) + """
                <section class="toolbar">
                    <h1>Ideas</h1>
                    <a class="button" href="/ideas/new">Submit idea</a>
                </section>
                """ + filters(statusFilter, categoryFilter, submitterFilter, search, sort, dir)
                + "<div class=\"table-wrap\"><table><thead><tr><th>ID</th><th>Title</th><th>Category</th><th>Status</th><th>Submitter</th><th>Avg</th><th>Ratings</th><th>Created</th></tr></thead><tbody>"
                + rows + "</tbody></table></div>"
                + pagination(ctx.query(), page, totalPages, filtered.size());
        html(ctx.exchange(), 200, layout(ctx.user(), "Ideas", body));
    }

    private static void createIdea(RequestContext ctx) throws IOException {
        Map<String, String> form = form(ctx.exchange());
        List<String> errors = validateIdeaForm(form);
        if (!errors.isEmpty()) {
            redirect(ctx.exchange(), "/ideas/new?error=" + enc(String.join(" ", errors)));
            return;
        }
        Instant now = Instant.now();
        Idea idea = new Idea(UUID.randomUUID().toString(), form.get("title").trim(),
                form.getOrDefault("description", "").trim(),
                Category.from(form.get("category")).orElse(Category.OTHER), ctx.user().id(),
                Status.SUBMITTED, now, now, "", "", null);
        REPOSITORY.addIdea(idea);
        redirect(ctx.exchange(), "/ideas/" + encPath(idea.id) + "?success=" + enc("Idea submitted."));
    }

    private static void ideaForm(RequestContext ctx, Idea idea, List<String> errors) throws IOException {
        String action = idea == null ? "/ideas/new" : "/ideas/" + encPath(idea.id) + "/edit";
        String title = idea == null ? "" : idea.title;
        String description = idea == null ? "" : idea.description;
        Category category = idea == null ? Category.PRODUCT : idea.category;
        String body = flash(ctx.flash()) + errors(errors) + "<h1>" + (idea == null ? "Submit idea" : "Edit idea") + "</h1>"
                + "<form method=\"post\" action=\"" + action + "\" class=\"panel stack\">"
                + "<label>Title <input name=\"title\" required value=\"" + escapeAttr(title) + "\"></label>"
                + "<label>Category <select name=\"category\">" + categoryOptions(category.name()) + "</select></label>"
                + "<label>Description <textarea name=\"description\" rows=\"8\">" + escape(description) + "</textarea></label>"
                + "<div class=\"actions\"><button>Save</button><a class=\"button secondary\" href=\"/ideas\">Cancel</a></div>"
                + "</form>";
        html(ctx.exchange(), 200, layout(ctx.user(), idea == null ? "Submit idea" : "Edit idea", body));
    }

    private static void editIdeaPage(RequestContext ctx, String id) throws IOException {
        Optional<Idea> idea = REPOSITORY.findIdea(id);
        if (idea.isEmpty()) {
            notFound(ctx);
            return;
        }
        if (!canEdit(ctx.user(), idea.get())) {
            redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?error=" + enc("Only the submitter can edit an idea before it is final."));
            return;
        }
        ideaForm(ctx, idea.get(), List.of());
    }

    private static void updateIdea(RequestContext ctx, String id) throws IOException {
        Optional<Idea> maybeIdea = REPOSITORY.findIdea(id);
        if (maybeIdea.isEmpty()) {
            notFound(ctx);
            return;
        }
        Idea idea = maybeIdea.get();
        if (!canEdit(ctx.user(), idea)) {
            text(ctx.exchange(), 403, "Only the submitter can edit an idea before it is final.");
            return;
        }
        Map<String, String> form = form(ctx.exchange());
        List<String> errors = validateIdeaForm(form);
        if (!errors.isEmpty()) {
            redirect(ctx.exchange(), "/ideas/" + encPath(id) + "/edit?error=" + enc(String.join(" ", errors)));
            return;
        }
        idea.title = form.get("title").trim();
        idea.description = form.getOrDefault("description", "").trim();
        idea.category = Category.from(form.get("category")).orElse(Category.OTHER);
        idea.updatedAt = Instant.now();
        REPOSITORY.save();
        redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?success=" + enc("Idea updated."));
    }

    private static void deleteIdea(RequestContext ctx, String id) throws IOException {
        Optional<Idea> idea = REPOSITORY.findIdea(id);
        if (idea.isEmpty()) {
            notFound(ctx);
            return;
        }
        if (!canEdit(ctx.user(), idea.get())) {
            text(ctx.exchange(), 403, "Only the submitter can delete an idea before it is final.");
            return;
        }
        REPOSITORY.deleteIdea(id);
        redirect(ctx.exchange(), "/ideas?success=" + enc("Idea deleted."));
    }

    private static void ideaDetail(RequestContext ctx, String id) throws IOException {
        Optional<Idea> maybeIdea = REPOSITORY.findIdea(id);
        if (maybeIdea.isEmpty()) {
            notFound(ctx);
            return;
        }
        Idea idea = maybeIdea.get();
        Aggregate agg = aggregate(idea.id);
        Optional<Rating> myRating = REPOSITORY.findRating(idea.id, ctx.user().id());
        boolean owner = idea.submitterId.equals(ctx.user().id());

        StringBuilder actions = new StringBuilder();
        if (canEdit(ctx.user(), idea)) {
            actions.append("<a class=\"button secondary\" href=\"/ideas/").append(encPath(idea.id)).append("/edit\">Edit</a>")
                    .append("<form method=\"post\" action=\"/ideas/").append(encPath(idea.id)).append("/delete\" onsubmit=\"return confirm('Delete this idea?')\"><button class=\"danger\">Delete</button></form>");
        }

        String ratingBox;
        if (owner) {
            ratingBox = "<div class=\"panel\"><h2>Your rating</h2><p class=\"hint\">You cannot rate your own idea.</p></div>";
        } else {
            ratingBox = "<div class=\"panel\"><h2>Your rating</h2>"
                    + "<form method=\"post\" action=\"/ideas/" + encPath(idea.id) + "/rate\" class=\"inline-form\">"
                    + "<select name=\"value\">" + ratingOptions(myRating.map(Rating::value).orElse(0)) + "</select>"
                    + "<button>" + (myRating.isPresent() ? "Update" : "Rate") + "</button></form>"
                    + (myRating.isPresent() ? "<form method=\"post\" action=\"/ideas/" + encPath(idea.id) + "/unrate\"><button class=\"secondary\">Remove rating</button></form>" : "")
                    + "</div>";
        }

        String reviewerBox = "";
        if (ctx.user().role() == Role.REVIEWER) {
            reviewerBox = "<div class=\"panel\"><h2>Reviewer workflow</h2>" + transitionControls(idea) + "</div>";
        }

        String note = idea.reviewNote == null || idea.reviewNote.isBlank()
                ? ""
                : "<dt>Review note</dt><dd>" + escape(idea.reviewNote) + "</dd>";
        String reviewAttribution = idea.reviewedById == null || idea.reviewedById.isBlank()
                ? ""
                : "<dt>Reviewed by</dt><dd>" + escape(userEmail(idea.reviewedById)) + "</dd>"
                + (idea.reviewedAt == null ? "" : "<dt>Reviewed at</dt><dd>" + escape(DATE_FORMAT.format(idea.reviewedAt)) + "</dd>");
        String body = flash(ctx.flash()) + "<section class=\"detail-head\"><div><p><a href=\"/ideas\">Back to ideas</a></p><h1>"
                + escape(idea.title) + "</h1></div><div class=\"actions\">" + actions + "</div></section>"
                + "<section class=\"grid two\"><div class=\"panel\"><dl class=\"facts\">"
                + "<dt>ID</dt><dd><code>" + escape(idea.id) + "</code></dd>"
                + "<dt>Category</dt><dd>" + escape(idea.category.label) + "</dd>"
                + "<dt>Status</dt><dd>" + statusPill(idea.status) + "</dd>"
                + "<dt>Submitter</dt><dd>" + escape(userEmail(idea.submitterId)) + "</dd>"
                + "<dt>Created</dt><dd>" + escape(DATE_FORMAT.format(idea.createdAt)) + "</dd>"
                + "<dt>Updated</dt><dd>" + escape(DATE_FORMAT.format(idea.updatedAt)) + "</dd>"
                + "<dt>Average rating</dt><dd>" + agg.formatted() + " from " + agg.count() + " rating(s)</dd>"
                + reviewAttribution + note + "</dl></div>"
                + "<div class=\"panel\"><h2>Description</h2><p class=\"pre\">" + escape(idea.description.isBlank() ? "No description supplied." : idea.description) + "</p></div></section>"
                + "<section class=\"grid two\">" + ratingBox + reviewerBox + "</section>";
        html(ctx.exchange(), 200, layout(ctx.user(), idea.title, body));
    }

    private static void rateIdea(RequestContext ctx, String id) throws IOException {
        Optional<Idea> idea = REPOSITORY.findIdea(id);
        if (idea.isEmpty()) {
            notFound(ctx);
            return;
        }
        if (idea.get().submitterId.equals(ctx.user().id())) {
            text(ctx.exchange(), 403, "You cannot rate your own idea.");
            return;
        }
        Map<String, String> form = form(ctx.exchange());
        int value = parseInt(form.get("value"), 0);
        if (value < 1 || value > 5) {
            redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?error=" + enc("Choose a rating from 1 to 5."));
            return;
        }
        REPOSITORY.upsertRating(new Rating(id, ctx.user().id(), value));
        redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?success=" + enc("Rating saved."));
    }

    private static void removeRating(RequestContext ctx, String id) throws IOException {
        REPOSITORY.removeRating(id, ctx.user().id());
        redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?success=" + enc("Rating removed."));
    }

    private static void transitionIdea(RequestContext ctx, String id) throws IOException {
        Optional<Idea> maybeIdea = REPOSITORY.findIdea(id);
        if (maybeIdea.isEmpty()) {
            notFound(ctx);
            return;
        }
        if (ctx.user().role() != Role.REVIEWER) {
            text(ctx.exchange(), 403, "Only reviewers can change idea status.");
            return;
        }
        Map<String, String> form = form(ctx.exchange());
        Optional<Status> target = Status.from(form.getOrDefault("status", ""));
        if (target.isEmpty()) {
            redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?error=" + enc("Choose a valid target status."));
            return;
        }
        Idea idea = maybeIdea.get();
        if (!allowedTransition(idea.status, target.get())) {
            text(ctx.exchange(), 400, "That status transition is not permitted.");
            return;
        }
        Instant now = Instant.now();
        idea.status = target.get();
        idea.updatedAt = now;
        idea.reviewedById = ctx.user().id();
        idea.reviewedAt = now;
        if (idea.status == Status.SELECTED || idea.status == Status.REJECTED) {
            idea.reviewNote = form.getOrDefault("reviewNote", "").trim();
        }
        REPOSITORY.save();
        redirect(ctx.exchange(), "/ideas/" + encPath(id) + "?success=" + enc("Status updated."));
    }

    private static boolean allowedTransition(Status from, Status to) {
        return (from == Status.SUBMITTED && to == Status.UNDER_REVIEW)
                || (from == Status.UNDER_REVIEW && to == Status.SELECTED)
                || (from == Status.UNDER_REVIEW && to == Status.REJECTED)
                || (from == Status.SUBMITTED && to == Status.REJECTED);
    }

    private static String transitionControls(Idea idea) {
        List<Status> targets = new ArrayList<>();
        if (idea.status == Status.SUBMITTED) {
            targets.add(Status.UNDER_REVIEW);
            targets.add(Status.REJECTED);
        } else if (idea.status == Status.UNDER_REVIEW) {
            targets.add(Status.SELECTED);
            targets.add(Status.REJECTED);
        }
        if (targets.isEmpty()) return "<p class=\"hint\">This idea has reached a final status.</p>";
        String options = targets.stream()
                .map(s -> "<option value=\"" + s.name() + "\">" + escape(s.label) + "</option>")
                .collect(Collectors.joining());
        return "<form method=\"post\" action=\"/ideas/" + encPath(idea.id) + "/status\" class=\"stack\">"
                + "<label>Move to <select name=\"status\">" + options + "</select></label>"
                + "<label>Review note <textarea name=\"reviewNote\" rows=\"3\" placeholder=\"Optional for selected or rejected\"></textarea></label>"
                + "<button>Update status</button></form>";
    }

    private static List<String> validateIdeaForm(Map<String, String> form) {
        List<String> errors = new ArrayList<>();
        if (form.getOrDefault("title", "").trim().isBlank()) errors.add("Title is required.");
        if (Category.from(form.getOrDefault("category", "")).isEmpty()) errors.add("Choose one of the defined categories.");
        return errors;
    }

    private static boolean canEdit(User user, Idea idea) {
        return idea.submitterId.equals(user.id()) && idea.status.editable();
    }

    private static Aggregate aggregate(String ideaId) {
        List<Rating> ratings = REPOSITORY.ratingsForIdea(ideaId);
        double avg = ratings.stream().mapToInt(Rating::value).average().orElse(0);
        return new Aggregate(avg, ratings.size());
    }

    private static String filters(String status, String category, String submitter, String search, String sort, String dir) {
        return "<form class=\"filters\" method=\"get\" action=\"/ideas\">"
                + "<input name=\"q\" placeholder=\"Search title or description\" value=\"" + escapeAttr(search) + "\">"
                + "<select name=\"status\"><option value=\"\">All statuses</option>" + statusOptions(status) + "</select>"
                + "<select name=\"category\"><option value=\"\">All categories</option>" + categoryOptions(category) + "</select>"
                + "<select name=\"submitter\"><option value=\"all\"" + selected(submitter, "all") + ">All submitters</option><option value=\"mine\"" + selected(submitter, "mine") + ">Mine</option></select>"
                + "<select name=\"sort\"><option value=\"created\"" + selected(sort, "created") + ">Created</option><option value=\"average\"" + selected(sort, "average") + ">Average rating</option><option value=\"count\"" + selected(sort, "count") + ">Rating count</option></select>"
                + "<select name=\"dir\"><option value=\"desc\"" + selected(dir, "desc") + ">Desc</option><option value=\"asc\"" + selected(dir, "asc") + ">Asc</option></select>"
                + "<button>Apply</button><a class=\"button secondary\" href=\"/ideas\">Clear</a></form>";
    }

    private static String pagination(Map<String, String> query, int page, int totalPages, int total) {
        Map<String, String> first = new LinkedHashMap<>(query);
        Map<String, String> prev = new LinkedHashMap<>(query);
        Map<String, String> next = new LinkedHashMap<>(query);
        Map<String, String> last = new LinkedHashMap<>(query);
        first.put("page", "1");
        prev.put("page", String.valueOf(Math.max(1, page - 1)));
        next.put("page", String.valueOf(Math.min(totalPages, page + 1)));
        last.put("page", String.valueOf(totalPages));
        String firstClass = page <= 1 ? "button secondary disabled" : "button secondary";
        String prevClass = page <= 1 ? "button secondary disabled" : "button secondary";
        String nextClass = page >= totalPages ? "button secondary disabled" : "button secondary";
        String lastClass = page >= totalPages ? "button secondary disabled" : "button secondary";
        String numbers = pageNumbers(query, page, totalPages);
        return "<nav class=\"pager\"><span>" + total + " idea(s), page " + page + " of " + totalPages + "</span>"
                + "<a class=\"" + firstClass + "\" href=\"/ideas?" + toQuery(first) + "\">First</a>"
                + "<a class=\"" + prevClass + "\" href=\"/ideas?" + toQuery(prev) + "\">Previous</a>"
                + numbers
                + "<a class=\"" + nextClass + "\" href=\"/ideas?" + toQuery(next) + "\">Next</a>"
                + "<a class=\"" + lastClass + "\" href=\"/ideas?" + toQuery(last) + "\">Last</a></nav>";
    }

    private static String pageNumbers(Map<String, String> query, int page, int totalPages) {
        int start = Math.max(1, page - 2);
        int end = Math.min(totalPages, page + 2);
        StringBuilder links = new StringBuilder();
        for (int i = start; i <= end; i++) {
            Map<String, String> pageQuery = new LinkedHashMap<>(query);
            pageQuery.put("page", String.valueOf(i));
            if (i == page) {
                links.append("<span class=\"page-current\">").append(i).append("</span>");
            } else {
                links.append("<a class=\"button secondary compact\" href=\"/ideas?")
                        .append(toQuery(pageQuery)).append("\">").append(i).append("</a>");
            }
        }
        return links.toString();
    }

    private static String layout(User user, String title, String body) {
        String nav = user == null ? "" : "<nav><a href=\"/ideas\" class=\"brand\">Ideas</a><div><span>"
                + escape(user.email()) + " (" + user.role().name().toLowerCase(Locale.ROOT) + ")</span>"
                + "<form method=\"post\" action=\"/logout\"><button class=\"linklike\">Sign out</button></form></div></nav>";
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<title>" + escape(title) + "</title><link rel=\"stylesheet\" href=\"/assets/style.css\"></head><body>"
                + nav + "<main>" + body + "</main></body></html>";
    }

    private static String authShell(String heading, String inner, Flash flash) {
        return "<section class=\"auth panel\"><h1>" + escape(heading) + "</h1>" + flash(flash) + inner + "</section>";
    }

    private static String flash(Flash flash) {
        if (flash == null || flash.message().isBlank()) return "";
        return "<p class=\"" + escapeAttr(flash.type()) + "\">" + escape(flash.message()) + "</p>";
    }

    private static String errors(List<String> errors) {
        if (errors.isEmpty()) return "";
        return "<p class=\"error\">" + escape(String.join(" ", errors)) + "</p>";
    }

    private static Flash flashFromQuery(Map<String, String> query) {
        if (query.containsKey("error")) return new Flash("error", query.get("error"));
        if (query.containsKey("success")) return new Flash("success", query.get("success"));
        return null;
    }

    private static String categoryOptions(String current) {
        return java.util.Arrays.stream(Category.values())
                .map(c -> "<option value=\"" + c.name() + "\"" + selected(current, c.name()) + ">" + escape(c.label) + "</option>")
                .collect(Collectors.joining());
    }

    private static String statusOptions(String current) {
        return java.util.Arrays.stream(Status.values())
                .map(s -> "<option value=\"" + s.name() + "\"" + selected(current, s.name()) + ">" + escape(s.label) + "</option>")
                .collect(Collectors.joining());
    }

    private static String ratingOptions(int current) {
        StringBuilder out = new StringBuilder("<option value=\"\">Choose</option>");
        for (int i = 1; i <= 5; i++) {
            out.append("<option value=\"").append(i).append("\"").append(current == i ? " selected" : "")
                    .append(">").append(i).append("</option>");
        }
        return out.toString();
    }

    private static String selected(String actual, String expected) {
        return Objects.equals(actual, expected) ? " selected" : "";
    }

    private static String statusPill(Status status) {
        return "<span class=\"pill " + status.name().toLowerCase(Locale.ROOT).replace('_', '-') + "\">" + escape(status.label) + "</span>";
    }

    private static String td(String value) {
        return "<td>" + value + "</td>";
    }

    private static String userEmail(String userId) {
        return REPOSITORY.findUser(userId).map(User::email).orElse("Unknown user");
    }

    private static void notFound(RequestContext ctx) throws IOException {
        html(ctx.exchange(), 404, layout(ctx.user(), "Not found", "<h1>Idea not found</h1>"));
    }

    private static void methodNotAllowed(HttpExchange exchange) throws IOException {
        text(exchange, 405, "Method not allowed");
    }

    private static Optional<User> currentUser(HttpExchange exchange) {
        Optional<String> sid = sessionId(exchange);
        return sid.flatMap(id -> Optional.ofNullable(SESSIONS.get(id))).flatMap(REPOSITORY::findUser);
    }

    private static Optional<String> sessionId(HttpExchange exchange) {
        List<String> cookies = exchange.getRequestHeaders().getOrDefault("Cookie", List.of());
        for (String header : cookies) {
            for (HttpCookie cookie : HttpCookie.parse(header)) {
                if (cookie.getName().equals("SESSION")) return Optional.of(cookie.getValue());
            }
        }
        return Optional.empty();
    }

    private static void startSession(HttpExchange exchange, User user) {
        String id = UUID.randomUUID().toString();
        SESSIONS.put(id, user.id());
        cookie(exchange, "SESSION", id, -1);
    }

    private static void cookie(HttpExchange exchange, String name, String value, int maxAge) {
        String cookie = name + "=" + value + "; Path=/; HttpOnly; SameSite=Lax";
        if (maxAge >= 0) cookie += "; Max-Age=" + maxAge;
        exchange.getResponseHeaders().add("Set-Cookie", cookie);
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return parseQuery(body);
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = dec(parts[0]);
            String value = parts.length > 1 ? dec(parts[1]) : "";
            map.put(key, value);
        }
        return map;
    }

    private static List<String> parts(String path) {
        return java.util.Arrays.stream(path.split("/"))
                .filter(p -> !p.isBlank())
                .map(IdeasApp::dec)
                .toList();
    }

    private static String toQuery(Map<String, String> query) {
        return query.entrySet().stream()
                .filter(e -> !e.getKey().equals("success") && !e.getKey().equals("error"))
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String shortId(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String encPath(String value) {
        return enc(value).replace("+", "%20");
    }

    private static String dec(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String escapeAttr(String value) {
        return escape(value).replace("\"", "&quot;");
    }

    private static void html(HttpExchange exchange, int status, String body) throws IOException {
        bytes(exchange, status, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void text(HttpExchange exchange, int status, String body) throws IOException {
        bytes(exchange, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void css(HttpExchange exchange) throws IOException {
        bytes(exchange, 200, "text/css; charset=utf-8", CSS.getBytes(StandardCharsets.UTF_8));
    }

    private static void bytes(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(303, -1);
        exchange.close();
    }

    static final class Repository {
        private final Path dir;
        private final Path usersFile;
        private final Path ideasFile;
        private final Path ratingsFile;
        private final List<User> users = new ArrayList<>();
        private final List<Idea> ideas = new ArrayList<>();
        private final List<Rating> ratings = new ArrayList<>();

        Repository(Path dir) {
            this.dir = dir;
            this.usersFile = dir.resolve("users.tsv");
            this.ideasFile = dir.resolve("ideas.tsv");
            this.ratingsFile = dir.resolve("ratings.tsv");
        }

        synchronized void load() {
            try {
                Files.createDirectories(dir);
                loadUsers();
                loadIdeas();
                loadRatings();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        synchronized void seedReviewer() {
            if (findUserByEmail("reviewer@example.com").isEmpty()) {
                addUser(new User(UUID.randomUUID().toString(), "reviewer@example.com",
                        Passwords.hash("reviewer123"), Role.REVIEWER));
            }
        }

        synchronized Optional<User> findUserByEmail(String email) {
            return users.stream().filter(u -> u.email().equalsIgnoreCase(email)).findFirst();
        }

        synchronized Optional<User> findUser(String id) {
            return users.stream().filter(u -> u.id().equals(id)).findFirst();
        }

        synchronized List<Idea> ideas() {
            return ideas.stream().map(this::copy).collect(Collectors.toCollection(ArrayList::new));
        }

        synchronized Optional<Idea> findIdea(String id) {
            return ideas.stream().filter(i -> i.id.equals(id)).findFirst();
        }

        synchronized List<Rating> ratingsForIdea(String ideaId) {
            return ratings.stream().filter(r -> r.ideaId().equals(ideaId)).toList();
        }

        synchronized Optional<Rating> findRating(String ideaId, String userId) {
            return ratings.stream().filter(r -> r.ideaId().equals(ideaId) && r.userId().equals(userId)).findFirst();
        }

        synchronized void addUser(User user) {
            users.add(user);
            save();
        }

        synchronized void addIdea(Idea idea) {
            ideas.add(idea);
            save();
        }

        synchronized void deleteIdea(String id) {
            ideas.removeIf(i -> i.id.equals(id));
            ratings.removeIf(r -> r.ideaId().equals(id));
            save();
        }

        synchronized void upsertRating(Rating rating) {
            ratings.removeIf(r -> r.ideaId().equals(rating.ideaId()) && r.userId().equals(rating.userId()));
            ratings.add(rating);
            save();
        }

        synchronized void removeRating(String ideaId, String userId) {
            ratings.removeIf(r -> r.ideaId().equals(ideaId) && r.userId().equals(userId));
            save();
        }

        synchronized void save() {
            try {
                Files.createDirectories(dir);
                try (BufferedWriter writer = Files.newBufferedWriter(usersFile, StandardCharsets.UTF_8)) {
                    for (User user : users) {
                        writer.write(String.join("\t", b64(user.id()), b64(user.email()), b64(user.passwordHash()), user.role().name()));
                        writer.newLine();
                    }
                }
                try (BufferedWriter writer = Files.newBufferedWriter(ideasFile, StandardCharsets.UTF_8)) {
                    for (Idea idea : ideas) {
                        writer.write(String.join("\t", b64(idea.id), b64(idea.title), b64(idea.description),
                                idea.category.name(), b64(idea.submitterId), idea.status.name(),
                                idea.createdAt.toString(), idea.updatedAt.toString(), b64(idea.reviewNote == null ? "" : idea.reviewNote),
                                b64(idea.reviewedById == null ? "" : idea.reviewedById),
                                idea.reviewedAt == null ? "" : idea.reviewedAt.toString()));
                        writer.newLine();
                    }
                }
                try (BufferedWriter writer = Files.newBufferedWriter(ratingsFile, StandardCharsets.UTF_8)) {
                    for (Rating rating : ratings) {
                        writer.write(String.join("\t", b64(rating.ideaId()), b64(rating.userId()), String.valueOf(rating.value())));
                        writer.newLine();
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private void loadUsers() throws IOException {
            if (!Files.exists(usersFile)) return;
            try (BufferedReader reader = Files.newBufferedReader(usersFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 4) users.add(new User(unb64(p[0]), unb64(p[1]), unb64(p[2]), Role.valueOf(p[3])));
                }
            }
        }

        private void loadIdeas() throws IOException {
            if (!Files.exists(ideasFile)) return;
            try (BufferedReader reader = Files.newBufferedReader(ideasFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 9) {
                        String reviewedById = p.length >= 10 ? unb64(p[9]) : "";
                        Instant reviewedAt = p.length >= 11 && !p[10].isBlank() ? Instant.parse(p[10]) : null;
                        ideas.add(new Idea(unb64(p[0]), unb64(p[1]), unb64(p[2]), Category.valueOf(p[3]),
                                unb64(p[4]), Status.valueOf(p[5]), Instant.parse(p[6]), Instant.parse(p[7]), unb64(p[8]),
                                reviewedById, reviewedAt));
                    }
                }
            }
        }

        private void loadRatings() throws IOException {
            if (!Files.exists(ratingsFile)) return;
            try (BufferedReader reader = Files.newBufferedReader(ratingsFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 3) ratings.add(new Rating(unb64(p[0]), unb64(p[1]), Integer.parseInt(p[2])));
                }
            }
        }

        private Idea copy(Idea idea) {
            return new Idea(idea.id, idea.title, idea.description, idea.category, idea.submitterId,
                    idea.status, idea.createdAt, idea.updatedAt, idea.reviewNote, idea.reviewedById, idea.reviewedAt);
        }

        private static String b64(String value) {
            return Base64.getUrlEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private static String unb64(String value) {
            return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
        }
    }

    static final class Passwords {
        private static final int ITERATIONS = 120_000;
        private static final int KEY_LENGTH = 256;

        static String hash(String password) {
            byte[] salt = new byte[16];
            RANDOM.nextBytes(salt);
            byte[] hash = pbkdf(password.toCharArray(), salt);
            return "pbkdf2$" + ITERATIONS + "$" + Base64.getUrlEncoder().encodeToString(salt)
                    + "$" + Base64.getUrlEncoder().encodeToString(hash);
        }

        static boolean verify(String password, String stored) {
            try {
                String[] parts = stored.split("\\$");
                if (parts.length != 4 || !parts[0].equals("pbkdf2")) return false;
                byte[] salt = Base64.getUrlDecoder().decode(parts[2]);
                byte[] expected = Base64.getUrlDecoder().decode(parts[3]);
                byte[] actual = pbkdf(password.toCharArray(), salt);
                return java.security.MessageDigest.isEqual(expected, actual);
            } catch (RuntimeException e) {
                return false;
            }
        }

        private static byte[] pbkdf(char[] password, byte[] salt) {
            try {
                PBEKeySpec spec = new PBEKeySpec(password, salt, ITERATIONS, KEY_LENGTH);
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final String CSS = """
            :root { color-scheme: light; font-family: Inter, ui-sans-serif, system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background: #f6f7f9; color: #1e2933; }
            * { box-sizing: border-box; }
            body { margin: 0; }
            nav { height: 64px; display: flex; justify-content: space-between; align-items: center; padding: 0 28px; background: #ffffff; border-bottom: 1px solid #d9dee7; }
            nav > div { display: flex; gap: 18px; align-items: center; color: #52606d; font-size: 14px; }
            nav form { margin: 0; }
            main { max-width: 1180px; margin: 0 auto; padding: 30px 20px 56px; }
            h1 { margin: 0 0 18px; font-size: 32px; line-height: 1.15; }
            h2 { margin: 0 0 14px; font-size: 18px; }
            a { color: #0f766e; font-weight: 650; text-decoration: none; }
            a:hover { text-decoration: underline; }
            .brand { color: #1e2933; font-size: 20px; font-weight: 800; }
            .toolbar, .detail-head { display: flex; justify-content: space-between; gap: 18px; align-items: flex-start; margin-bottom: 18px; }
            .panel { background: #ffffff; border: 1px solid #d9dee7; border-radius: 8px; padding: 18px; box-shadow: 0 1px 2px rgba(16, 24, 40, .04); }
            .auth { max-width: 420px; margin: 56px auto; }
            .stack { display: grid; gap: 14px; }
            .grid { display: grid; gap: 18px; margin-top: 18px; }
            .two { grid-template-columns: repeat(2, minmax(0, 1fr)); }
            label { display: grid; gap: 7px; color: #3e4c59; font-weight: 700; font-size: 14px; }
            input, select, textarea { width: 100%; border: 1px solid #b8c2cc; border-radius: 6px; padding: 10px 11px; font: inherit; background: #fff; color: #1e2933; }
            textarea { resize: vertical; }
            button, .button { border: 1px solid #0f766e; border-radius: 6px; padding: 10px 14px; background: #0f766e; color: #fff; font-weight: 800; cursor: pointer; display: inline-flex; align-items: center; justify-content: center; min-height: 40px; }
            button:hover, .button:hover { background: #115e59; text-decoration: none; }
            .secondary { background: #ffffff; color: #0f766e; }
            .secondary:hover { background: #ecfdf5; }
            .danger { background: #b42318; border-color: #b42318; }
            .danger:hover { background: #8f1d15; }
            .linklike { background: transparent; border: 0; color: #0f766e; padding: 0; min-height: 0; font: inherit; font-weight: 750; }
            .linklike:hover { background: transparent; text-decoration: underline; }
            .actions { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
            .filters { display: grid; grid-template-columns: minmax(220px, 1fr) repeat(5, minmax(130px, auto)) auto auto; gap: 10px; align-items: end; margin-bottom: 18px; }
            .table-wrap { overflow-x: auto; background: #fff; border: 1px solid #d9dee7; border-radius: 8px; }
            table { width: 100%; border-collapse: collapse; min-width: 900px; }
            th, td { padding: 12px 14px; text-align: left; border-bottom: 1px solid #edf1f5; vertical-align: middle; }
            th { color: #52606d; font-size: 12px; text-transform: uppercase; letter-spacing: 0; background: #fbfcfd; }
            tr:last-child td { border-bottom: 0; }
            .empty { text-align: center; color: #66788a; padding: 34px; }
            .pill { display: inline-flex; border-radius: 999px; padding: 4px 9px; font-size: 12px; font-weight: 800; background: #e4e7eb; color: #3e4c59; }
            .under-review { background: #fef3c7; color: #92400e; }
            .selected { background: #dcfce7; color: #166534; }
            .rejected { background: #fee2e2; color: #991b1b; }
            .facts { display: grid; grid-template-columns: 130px 1fr; gap: 10px 16px; margin: 0; }
            dt { color: #66788a; font-weight: 800; }
            dd { margin: 0; }
            .pre { white-space: pre-wrap; margin: 0; color: #334e68; }
            .inline-form { display: flex; gap: 10px; align-items: end; margin-bottom: 10px; }
            .inline-form select { max-width: 160px; }
            .pager { display: flex; justify-content: flex-end; align-items: center; gap: 10px; margin-top: 16px; color: #52606d; }
            .compact { min-width: 40px; padding-left: 10px; padding-right: 10px; }
            .page-current { min-width: 40px; min-height: 40px; display: inline-flex; align-items: center; justify-content: center; border-radius: 6px; background: #1e2933; color: #ffffff; font-weight: 800; }
            .disabled { pointer-events: none; opacity: .45; }
            .error { background: #fee2e2; color: #991b1b; border: 1px solid #fecaca; padding: 10px 12px; border-radius: 6px; }
            .success { background: #dcfce7; color: #166534; border: 1px solid #bbf7d0; padding: 10px 12px; border-radius: 6px; }
            .hint { color: #66788a; }
            code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: .9em; }
            @media (max-width: 860px) {
                nav { height: auto; padding: 16px 18px; align-items: flex-start; gap: 12px; }
                nav, nav > div, .toolbar, .detail-head { flex-direction: column; }
                h1 { font-size: 26px; }
                .filters { grid-template-columns: 1fr; }
                .two { grid-template-columns: 1fr; }
                .pager { justify-content: flex-start; flex-wrap: wrap; }
                .facts { grid-template-columns: 1fr; }
            }
            """;
}
