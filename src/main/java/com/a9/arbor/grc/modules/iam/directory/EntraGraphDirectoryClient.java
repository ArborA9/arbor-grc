package com.a9.arbor.grc.modules.iam.directory;

import com.a9.arbor.grc.modules.iam.web.dto.EmployeeDirectoryEntry;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * App-only Microsoft Graph calls using the tenant's existing SSO client id/secret.
 * Timeouts are short. Failures throw {@link GraphDirectoryException}; callers fail open.
 * Not used by the OIDC login path.
 *
 * <p>Invite search uses prefix {@code $filter} (reliable with Application {@code User.Read.All}).
 * {@code $search} is a fallback for name tokens only, without {@code $filter}/{@code $expand}
 * (those combinations return HTTP 400 or empty on Graph).
 */
@Component
public class EntraGraphDirectoryClient {

    private static final Logger log = LoggerFactory.getLogger(EntraGraphDirectoryClient.class);
    private static final ObjectMapper ERROR_JSON = new ObjectMapper();
    private static final String GRAPH = "https://graph.microsoft.com/v1.0";
    private static final String SCOPE = "https://graph.microsoft.com/.default";
    private static final int TOP = 20;
    private static final String USER_SELECT =
            "id,displayName,jobTitle,department,mail,userPrincipalName,accountEnabled";

    private final RestClient restClient;
    private final ConcurrentHashMap<String, CachedToken> tokens = new ConcurrentHashMap<>();

    public EntraGraphDirectoryClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    EntraGraphDirectoryClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * Distinct non-blank {@code user.department} values. Entra has no department directory object.
     * Stops after 20 pages so a huge tenant cannot hang the request.
     */
    public List<String> listDepartments(String entraDirectoryId, String clientId, String clientSecret) {
        String token = accessToken(entraDirectoryId, clientId, clientSecret);
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        String url = GRAPH + "/users?$select=department&$top=999&$filter="
                + enc("accountEnabled eq true");
        for (int page = 0; page < 20 && url != null; page++) {
            JsonNode body = getJson(token, url);
            for (JsonNode user : body.path("value")) {
                String department = textOrNull(user, "department");
                if (department != null) {
                    names.add(department);
                }
            }
            JsonNode next = body.get("@odata.nextLink");
            url = next == null || next.isNull() || next.asText().isBlank() ? null : next.asText();
        }
        return List.copyOf(names);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Whether this Entra account is enabled. Empty when Graph has no matching user
     * (mail and UPN both miss). Callers treat empty and transport errors as "unknown".
     */
    public Optional<Boolean> accountEnabled(String entraDirectoryId, String clientId,
                                            String clientSecret, String email) {
        String token = accessToken(entraDirectoryId, clientId, clientSecret);
        try {
            JsonNode one = getJson(token, GRAPH + "/users/" + encPath(email) + "?$select=accountEnabled");
            if (one != null && one.has("accountEnabled")) {
                return Optional.of(one.path("accountEnabled").asBoolean(true));
            }
        } catch (GraphDirectoryException e) {
            if (!isNotFound(e)) {
                throw e;
            }
        }
        String escaped = email.replace("'", "''");
        String filter = "mail eq '" + escaped + "' or userPrincipalName eq '" + escaped + "'";
        JsonNode page = getJson(token, GRAPH + "/users?$select=accountEnabled&$top=1&$filter=" + enc(filter));
        JsonNode values = page.path("value");
        if (!values.isArray() || values.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(values.get(0).path("accountEnabled").asBoolean(true));
    }

    public List<EmployeeDirectoryEntry> search(String entraDirectoryId, String clientId,
                                               String clientSecret, String query) {
        String token = accessToken(entraDirectoryId, clientId, clientSecret);
        // Prefix $filter works for names and emails. Do not combine $search with $filter or $expand
        // (Graph returns 400 Request_UnsupportedQuery or empty value arrays).
        LinkedHashMap<String, EmployeeDirectoryEntry> byId = new LinkedHashMap<>();
        for (EmployeeDirectoryEntry row : GraphUserMapper.fromUsersArray(
                getUsersByPrefix(token, query).path("value"))) {
            if (row.directoryId() != null) {
                byId.put(row.directoryId(), row);
            }
        }
        // Name tokens (no @): $search finds mid-string matches prefix misses. No $filter / $expand.
        if (query.indexOf('@') < 0 && byId.size() < TOP) {
            try {
                for (EmployeeDirectoryEntry row : GraphUserMapper.fromUsersArray(
                        getUsersBySearch(token, query).path("value"))) {
                    if (row.directoryId() != null) {
                        byId.putIfAbsent(row.directoryId(), row);
                    }
                }
            } catch (GraphDirectoryException e) {
                if (isAuthFailure(e)) {
                    throw e;
                }
                log.debug("Graph $search fallback skipped: {}", e.getMessage());
            }
        }
        List<EmployeeDirectoryEntry> rows = new ArrayList<>(byId.values());
        if (rows.size() > TOP) {
            return List.copyOf(rows.subList(0, TOP));
        }
        return List.copyOf(rows);
    }

    private JsonNode getUsersBySearch(String token, String query) {
        return getJson(token, searchUsersUrl(query));
    }

    private JsonNode getUsersByPrefix(String token, String query) {
        return getJson(token, prefixUsersUrl(query));
    }

    /** Package-visible for unit tests. No {@code $filter} / {@code $expand} with {@code $search}. */
    static String searchUsersUrl(String query) {
        String kql = "displayName:" + query
                + " OR mail:" + query
                + " OR userPrincipalName:" + query
                + " OR jobTitle:" + query
                + " OR department:" + query;
        return GRAPH + "/users"
                + "?$search=" + enc("\"" + kql + "\"")
                + "&$count=true"
                + "&$top=" + TOP
                + "&$select=" + enc(USER_SELECT);
    }

    /**
     * Package-visible for unit tests. Graph {@code $search} treats "." and "@" as token breaks,
     * so email typing (and name prefixes) use {@code startswith} filter only.
     */
    static String prefixUsersUrl(String query) {
        String literal = query.replace("'", "''");
        String filter = "accountEnabled eq true and ("
                + "startswith(mail,'" + literal + "') or "
                + "startswith(userPrincipalName,'" + literal + "') or "
                + "startswith(displayName,'" + literal + "'))";
        return GRAPH + "/users"
                + "?$top=" + TOP
                + "&$filter=" + enc(filter)
                + "&$select=" + enc(USER_SELECT);
    }

    private String accessToken(String entraDirectoryId, String clientId, String clientSecret) {
        String key = entraDirectoryId + "|" + clientId;
        CachedToken cached = tokens.get(key);
        if (cached != null && Instant.now().isBefore(cached.expiresAt())) {
            return cached.token();
        }
        String tokenUrl = "https://login.microsoftonline.com/" + entraDirectoryId + "/oauth2/v2.0/token";
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        form.add("scope", SCOPE);
        form.add("grant_type", "client_credentials");
        try {
            GraphTokenResponse body = restClient.post()
                    .uri(URI.create(tokenUrl))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        throw new GraphDirectoryException("Graph token HTTP " + res.getStatusCode().value()
                                + graphErrorSuffix(res.getBody()));
                    })
                    .body(GraphTokenResponse.class);
            if (body == null || body.accessToken() == null || body.accessToken().isBlank()) {
                throw new GraphDirectoryException("Graph token response had no access_token");
            }
            long ttl = body.expiresIn() > 120 ? body.expiresIn() - 60 : Math.max(body.expiresIn() - 10, 30);
            tokens.put(key, new CachedToken(body.accessToken(), Instant.now().plusSeconds(ttl)));
            return body.accessToken();
        } catch (GraphDirectoryException e) {
            throw e;
        } catch (RestClientException e) {
            throw new GraphDirectoryException("Graph token request failed", e);
        }
    }

    private JsonNode getJson(String token, String url) {
        try {
            // Absolute URI — do not pass as a URI template ($filter / $search are not variables).
            return restClient.get()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .header("ConsistencyLevel", "eventual")
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        throw new GraphDirectoryException("Graph HTTP " + res.getStatusCode().value()
                                + graphErrorSuffix(res.getBody()));
                    })
                    .body(JsonNode.class);
        } catch (GraphDirectoryException e) {
            throw e;
        } catch (RestClientException e) {
            throw new GraphDirectoryException("Graph request failed", e);
        }
    }

    private static String graphErrorSuffix(InputStream body) {
        if (body == null) {
            return "";
        }
        try {
            JsonNode err = ERROR_JSON.readTree(body).path("error");
            String code = err.path("code").asText("");
            String message = err.path("message").asText("");
            if (code.isEmpty() && message.isEmpty()) {
                return "";
            }
            if (message.length() > 160) {
                message = message.substring(0, 160);
            }
            return " (" + code + (message.isEmpty() ? "" : ": " + message) + ")";
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isNotFound(GraphDirectoryException e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("HTTP 404");
    }

    private static boolean isAuthFailure(GraphDirectoryException e) {
        String msg = e.getMessage();
        return msg != null && (msg.contains("HTTP 401") || msg.contains("HTTP 403"));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Object id is a GUID; encode anyway so a bad id cannot change the path. */
    private static String encPath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public record GraphTokenResponse(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("expires_in") long expiresIn
    ) {
    }

    private record CachedToken(String token, Instant expiresAt) {
    }
}
