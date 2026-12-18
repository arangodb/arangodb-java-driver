package resilience;

import ch.qos.logback.classic.Level;
import com.arangodb.ArangoDB;
import com.arangodb.ArangoDBAsync;
import com.arangodb.Protocol;
import com.arangodb.Request;
import com.arangodb.internal.ArangoRequestParam;
import com.arangodb.util.RawJson;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

@Tag("cluster")
public abstract class ClusterTest extends TestUtils {

    private static final String SERVER_ID_CURSOR_QUERY = "{\"query\":\"FOR i IN 1..2 RETURN i\",\"batchSize\":1,\"ttl\":1}";
    private static final Map<Long, String> serverIdsByCursorShortId = new ConcurrentHashMap<>();

    private static final List<Endpoint> endpoints = Arrays.asList(
            new Endpoint("cluster1", HOST, 18529, UPSTREAM_GW + ":8529"),
            new Endpoint("cluster2", HOST, 18539, UPSTREAM_GW + ":8539"),
            new Endpoint("cluster3", HOST, 18549, UPSTREAM_GW + ":8549")
    );

    @BeforeAll
    static void beforeAll() throws IOException {
        ToxiproxyClient client = new ToxiproxyClient(HOST, 8474);
        for (Endpoint endpoint : endpoints) {
            Proxy p = client.getProxyOrNull(endpoint.getName());
            if (p != null) {
                p.delete();
            }
            endpoint.setProxy(client.createProxy(endpoint.getName(), endpoint.getHost() + ":" + endpoint.getPort(), endpoint.getUpstream()));
            initServerId(endpoint);
        }
    }

    @AfterAll
    static void afterAll() throws IOException {
        for (Endpoint endpoint : endpoints) {
            endpoint.getProxy().delete();
        }
    }

    public ClusterTest() {
    }

    public ClusterTest(Map<Class<?>, Level> logLevels) {
        super(logLevels);
    }

    @BeforeEach
    void beforeEach() {
        enableAllEndpoints();
        logs.reset();
    }

    protected static List<Endpoint> getEndpoints() {
        return endpoints;
    }

    protected static ArangoDB.Builder dbBuilder() {
        ArangoDB.Builder builder = new ArangoDB.Builder();
        for (Endpoint endpoint : getEndpoints()) {
            builder.host(endpoint.getHost(), endpoint.getPort());
        }
        return builder.password(PASSWORD);
    }

    protected static Stream<Protocol> protocolProvider() {
        return Stream.of(Protocol.values())
                .filter(p -> !p.equals(Protocol.VST) || isLessThanVersion(3, 12));
    }

    protected static Stream<ArangoDB.Builder> builderProvider() {
        return protocolProvider().map(p -> dbBuilder().protocol(p));
    }

    protected static Stream<ArangoDB> adbProvider() {
        return builderProvider().map(ArangoDB.Builder::build);
    }

    protected static Stream<ArangoDBAsync> asyncAdbProvider() {
        return adbProvider().map(ArangoDB::async);
    }

    protected static String serverIdGET(ArangoDB adb) {
        return adb.execute(Request.builder()
                        .method(Request.Method.GET)
                        .path("/_admin/status")
                        .build(), ObjectNode.class)
                .getBody()
                .get("serverInfo")
                .get("serverId")
                .textValue();
    }

    protected static String serverIdGET(ArangoDBAsync adb) {
        try {
            return adb.execute(Request.builder()
                            .method(Request.Method.GET)
                            .path("/_admin/status")
                            .build(), ObjectNode.class)
                    .get()
                    .getBody()
                    .get("serverInfo")
                    .get("serverId")
                    .textValue();
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException(e);
        }
    }

    protected static String serverIdPOST(ArangoDB adb) {
        return serverIdForCursor(adb.execute(serverIdCursorRequest(), ObjectNode.class).getBody());
    }

    protected static String serverIdPOST(ArangoDBAsync adb) {
        try {
            return serverIdForCursor(adb.execute(serverIdCursorRequest(), ObjectNode.class).get().getBody());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            } else {
                throw new RuntimeException(e);
            }
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    private static Request<RawJson> serverIdCursorRequest() {
        return Request.<RawJson>builder()
                .db(ArangoRequestParam.SYSTEM)
                .method(Request.Method.POST)
                .path("/_api/cursor")
                .body(RawJson.of(SERVER_ID_CURSOR_QUERY))
                .build();
    }

    private static String serverIdForCursor(ObjectNode cursor) {
        long shortId = cursor.get("id").asLong() >> 40;
        String serverId = serverIdsByCursorShortId.get(shortId);
        if (serverId == null) {
            throw new IllegalStateException("No server ID registered for cursor server ID " + shortId);
        }
        return serverId;
    }

    private static void initServerId(Endpoint endpoint) {
        ArangoDB adb = new ArangoDB.Builder()
                .host(endpoint.getHost(), endpoint.getPort())
                .password(PASSWORD)
                .build();
        String serverId = serverIdGET(adb);
        endpoint.setServerId(serverId);
        ObjectNode cursor = adb.execute(serverIdCursorRequest(), ObjectNode.class).getBody();
        long shortId = cursor.get("id").asLong() >> 40;
        serverIdsByCursorShortId.put(shortId, serverId);
        adb.shutdown();
    }

    protected void enableAllEndpoints() {
        try {
            for (Endpoint endpoint : endpoints) {
                endpoint.getProxy().enable();
            }
            Thread.sleep(100);
        } catch (InterruptedException | IOException e) {
            throw new RuntimeException(e);
        }
    }

    protected void disableAllEndpoints() {
        try {
            for (Endpoint endpoint : endpoints) {
                endpoint.getProxy().disable();
            }
            Thread.sleep(100);
        } catch (InterruptedException | IOException e) {
            throw new RuntimeException(e);
        }
    }

}
