package de.craftsblock.craftsnet.api.websocket;

import com.sun.net.httpserver.Headers;
import de.craftsblock.craftscore.buffer.BufferUtil;
import de.craftsblock.craftscore.event.Cancellable;
import de.craftsblock.craftscore.json.Json;
import de.craftsblock.craftscore.utils.Utils;
import de.craftsblock.craftsnet.CraftsNet;
import de.craftsblock.craftsnet.api.RouteRegistry;
import de.craftsblock.craftsnet.api.RouteRegistry.EndpointMapping;
import de.craftsblock.craftsnet.api.annotations.ProcessPriority;
import de.craftsblock.craftsnet.api.http.HttpMethod;
import de.craftsblock.craftsnet.api.http.status.HttpStatus;
import de.craftsblock.craftsnet.api.http.status.HttpStatusException;
import de.craftsblock.craftsnet.api.middlewares.MiddlewareCallbackInfo;
import de.craftsblock.craftsnet.api.middlewares.MiddlewareRegistry;
import de.craftsblock.craftsnet.api.middlewares.WebsocketMiddleware;
import de.craftsblock.craftsnet.api.requirements.RequireAble;
import de.craftsblock.craftsnet.api.requirements.Requirement;
import de.craftsblock.craftsnet.api.session.Session;
import de.craftsblock.craftsnet.api.transformers.TransformerPerformer;
import de.craftsblock.craftsnet.api.utils.Context;
import de.craftsblock.craftsnet.api.utils.ProtocolVersion;
import de.craftsblock.craftsnet.api.utils.Scheme;
import de.craftsblock.craftsnet.api.websocket.annotations.ApplyDecoder;
import de.craftsblock.craftsnet.api.websocket.codec.WebSocketSafeTypeDecoder;
import de.craftsblock.craftsnet.api.websocket.exception.FrameReadException;
import de.craftsblock.craftsnet.api.websocket.extensions.WebSocketExtension;
import de.craftsblock.craftsnet.builder.server.ServerTrust;
import de.craftsblock.craftsnet.builder.server.WebSocketServerBuilder;
import de.craftsblock.craftsnet.events.sockets.ClientConnectEvent;
import de.craftsblock.craftsnet.events.sockets.ClientDisconnectEvent;
import de.craftsblock.craftsnet.events.sockets.message.IncomingSocketMessageEvent;
import de.craftsblock.craftsnet.events.sockets.message.OutgoingSocketMessageEvent;
import de.craftsblock.craftsnet.events.sockets.message.ReceivedPingMessageEvent;
import de.craftsblock.craftsnet.events.sockets.message.ReceivedPongMessageEvent;
import de.craftsblock.craftsnet.utils.reflection.ReflectionUtils;
import de.craftsblock.craftsnet.utils.reflection.TypeUtils;
import de.craftsblock.logging.Logger;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Range;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The WebSocketClient class represents a WebSocket client that connects to the WebSocketServer.
 * <p>
 * When a WebSocket client connects, the server creates a new instance of this class to manage the client's connection.
 * The client sends a handshake request, and if the server validates it, the client is assigned to a specific endpoint
 * based on the requested path. The client continuously listens for incoming messages and invokes the appropriate
 * endpoint's method to process the received data.
 * <p>
 * The class also handles the disconnection of the client, sending messages, and reading headers and messages from the socket.
 *
 * @author Philipp Maywald
 * @author CraftsBlock
 * @see WebSocketServer
 * @since 2.1.1-SNAPSHOT
 */
public class WebSocketClient implements Runnable, RequireAble {

    private static final String MESSAGE_TRIED_CONNECTING_ERROR = "%s tried to connect to %s \u001b[38;5;9m[%s]";

    private static final String WEBSOCKET_HANDSHAKE_MAGIC_TEXT = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final WebSocketServer server;
    private final Socket socket;
    private final Session session;
    private final Scheme scheme;
    private final List<WebSocketExtension> extensions;
    private final TransformerPerformer transformerPerformer;

    private final int connectedReadTimeout;
    private final int maxFrameSize;
    private final int maxHeaders;
    private final int maxHeaderBytes;
    private final int maxLineLength;
    private final int maxMessageSize;
    private final int maxUriLength;
    private final ServerTrust serverTrust;

    private SocketExchange exchange;
    private ProtocolVersion protocolVersion;
    private Headers headers;
    private String connectingIp;
    private String ip;
    private String path;
    private String domain;

    private final List<PreparedMapping> preparedMappings = new ArrayList<>();
    private EnumMap<ProcessPriority.Priority, List<EndpointMapping>> mappings;

    private InputStream reader;
    private OutputStream writer;
    private final Object writerLock = new Object();

    private final CraftsNet craftsNet;
    private final Logger<?> logger;

    private boolean active = false;
    private boolean connected = false;

    private boolean fragment;
    private int fragmentSize;

    private int closeCode = -1;
    private String closeReason = null;
    private boolean closeByServer = false;

    private record PreparedMapping(
            RouteRegistry.EndpointMapping mapping,
            String[] pathParameters,
            Function<Frame, Object> parameterConverter) {
    }

    /**
     * Creates a new WebSocketClient with the provided socket and server.
     *
     * @param craftsNet The CraftsNet instance which instantiates this
     * @param socket    The Socket used for communication with the client.
     * @param server    The WebSocketServer to which this client belongs.
     */
    public WebSocketClient(CraftsNet craftsNet, Socket socket, WebSocketServer server) {
        this.socket = socket;
        this.server = server;
        this.session = new Session();
        this.scheme = Scheme.WS.getSsl(server.isSSL());
        this.extensions = new ArrayList<>();

        WebSocketServerBuilder builder = server.getBuilder();
        this.connectedReadTimeout = builder.readTimeout();
        this.maxFrameSize = builder.maxFrameSize();
        this.maxHeaders = builder.maxHeaders();
        this.maxHeaderBytes = builder.maxHeaderSize();
        this.maxLineLength = builder.maxHeaderLineLength();
        this.maxMessageSize = builder.maxMessageSize();
        this.maxUriLength = builder.maxUriLength();
        this.serverTrust = builder.trust().build();
        this.fragment = builder.fragment();
        this.fragmentSize = builder.fragmentSize();

        this.craftsNet = craftsNet;
        this.logger = this.craftsNet.getLogger();

        this.transformerPerformer = new TransformerPerformer(this.craftsNet, 2, e -> {
            if (!isConnected()) {
                return;
            }

            sendMessage("Could not process transformer: " + e.getMessage());
            disconnect();
        });
    }

    /**
     * Runs the WebSocket client to handle incoming messages and manage connections.
     * This method reads the client's headers, sends a handshake to establish the WebSocket connection,
     * and then processes incoming messages from the client using a registered endpoint.
     */
    @Override
    public void run() {
        if (this.active) {
            throw new IllegalStateException("This websocket client is already running!");
        }

        this.connectingIp = socket.getInetAddress().getHostAddress();

        this.active = true;
        try {
            reader = new BufferedInputStream(socket.getInputStream(), 8192);
            writer = socket.getOutputStream();
            headers = readHeaders();

            this.ip = serverTrust.extractIp(this.connectingIp, this.headers, this.connectingIp);
            if (!this.connectingIp.equals(this.ip) && !ServerTrust.isValidIp(this.ip)) {
                disconnectHttp(HttpStatus.ClientError.BAD_REQUEST, "Invalid proxied ip header");
                return;
            }

            int secWebsocketVersion = headers.containsKey("Sec-WebSocket-Version")
                    ? Integer.parseInt(headers.getFirst("Sec-WebSocket-Version"))
                    : 0;
            this.protocolVersion = new ProtocolVersion(this.scheme, secWebsocketVersion, 0);

            this.exchange = new SocketExchange(new Context(), this.protocolVersion, this.server, this, UUID.randomUUID());

            if (!"websocket".equalsIgnoreCase(headers.getFirst("Upgrade"))) {
                disconnectHttp(HttpStatus.ClientError.UPGRADE_REQUIRED);
                return;
            }

            if (path == null) {
                logger.warning("The path could not be loaded. (Maybe an unsupported request method?)");
                disconnect();
                return;
            }

            if (path.length() >= maxUriLength) {
                disconnectHttp(HttpStatus.ClientError.URI_TOO_LONG);
                return;
            }

            this.domain = serverTrust.extractHost(this.connectingIp, this.headers);
            if (!ServerTrust.isValidDomain(domain)) {
                disconnectHttp(HttpStatus.ClientError.BAD_REQUEST, "Invalid Host header");
                return;
            }

            if (getHeader("Sec-websocket-extensions") != null) {
                for (String extension : getHeader("Sec-websocket-extensions").split(";\\s+")) {
                    if (craftsNet.getWebSocketExtensionRegistry().hasExtension(extension)) {
                        this.extensions.add(craftsNet.getWebSocketExtensionRegistry().getExtensionByName(extension));
                    }
                }
            }

            sendHandshake();
            socket.setSoTimeout(this.connectedReadTimeout);
            this.connected = true;
        } catch (HttpStatusException e) {
            disconnectHttp(e.getStatus(), e.getMessage());
            return;
        } catch (Throwable e) {
            logger.warning(this.connectingIp + " failed connection", e);
            return;
        }

        try {
            Collections.reverse(extensions);

            this.mappings = getEndpoint();
            this.prepareMappings();

            ClientConnectEvent event = new ClientConnectEvent(exchange);
            craftsNet.getListenerRegistry().call(event);
            if (preCloseCancelled(event, event.getCancelReason())) {
                return;
            }

            MiddlewareCallbackInfo callbackInfo = performForEachAvailableMiddleware(
                    (info, middleware) -> middleware.handleConnect(info, exchange)
            );

            if (preCloseCancelled(callbackInfo, callbackInfo.getCancelReason())) {
                return;
            }

            if (!event.isAllowedWithoutMapping() && (mappings == null || mappings.isEmpty())) {
                logger.debug("%s connected to %s \u001b[38;5;9m[NOT FOUND]", ip, path);
                closeInternally(ClosureCode.POLICY_VIOLATION, "The requested path does not match any API endpoint", true);
                return;
            }

            server.add(path, this);

            logger.info("%s connected to %s", ip, path);

            AtomicBoolean continueReading = new AtomicBoolean(true);
            while (!Thread.currentThread().isInterrupted() && continueReading.get() && isConnected()) {
                Frame frame = readMessage();
                handleIncomingMessage(frame, continueReading);

                if (frame != null) {
                    Arrays.fill(frame.getData(), (byte) 0);
                }
            }
        } catch (SocketTimeoutException e) {
            closeInternally(
                    4000,
                    "Read timeout".getBytes(StandardCharsets.UTF_8),
                    false
            );
        } catch (SocketException ignored) {
        } catch (FrameReadException e) {
            closeInternally(e.getClosureCode(), e.getMessage(), true);
        } catch (Throwable t) {
            if (t instanceof IOException ioException && ioException.getMessage().contains("EOF")) {
                logger.error("EOF: No more data can be read from the input streams!", t);
                return;
            }
            createErrorLog(t, this.exchange.id());
        } finally {
            disconnect();
        }
    }

    /**
     * Check if the connection should be pre closed and close if it should be closed.
     *
     * @param cancellable     The {@link Cancellable} to check.
     * @param rawCancelReason The cancel reason if available.
     * @return {@code true} when canceled, {@code false} otherwise.
     */
    private boolean preCloseCancelled(Cancellable cancellable, String rawCancelReason) {
        if (cancellable.isCancelled()) {
            String cancelReason = rawCancelReason == null || rawCancelReason.isBlank() ? "Aborted" : rawCancelReason;

            logger.debug(MESSAGE_TRIED_CONNECTING_ERROR, ip, path, cancelReason.toUpperCase());
            closeInternally(ClosureCode.NORMAL, cancelReason, true);
            return true;
        }
        return false;
    }

    /**
     * Uses the {@link #mappings} to generate {@link PreparedMapping}
     * which then can be handled by {@link #handleMapping(PreparedMapping, Frame)}
     * for each message.
     */
    private void prepareMappings() {
        preparedMappings.clear();

        if (mappings == null || mappings.isEmpty()) {
            return;
        }

        for (List<EndpointMapping> mappingList : mappings.values()) {
            for (EndpointMapping mapping : mappingList) {
                Pattern validator = mapping.validator();
                Matcher matcher = validator.matcher(path);

                if (!matcher.matches()) {
                    sendMessage(Json.empty()
                            .set("error", "There was an unexpected error while matching!")
                            .toString());
                    continue;
                }

                int pathParametersCount = matcher.groupCount() - 1;
                String[] pathParameters = new String[pathParametersCount];
                for (int i = 1; i <= pathParametersCount; i++) {
                    pathParameters[i - 1] = matcher.group(i + 1);
                }

                preparedMappings.add(new PreparedMapping(
                        mapping,
                        pathParameters,
                        this.createParameterConverter(mapping.method())
                ));
            }
        }
    }

    /**
     * Creates a parameter converter for the incoming websocket data.
     * <p>
     * It uses the {@link Method} that should be executed and extracts the
     * wanted type. Then it creates a {@link Function} which is capable of
     * converting the incoming {@link Frame} to the desired parameter type.
     *
     * @param method The {@link Method} for which the converter should be created.
     * @return The {@link Function} which converts the {@link Frame}.
     */
    private Function<Frame, Object> createParameterConverter(Method method) {
        if (method.getParameterCount() < 2) {
            return Frame::getData;
        }

        ApplyDecoder applyDecoder = method.getAnnotation(ApplyDecoder.class);
        if (applyDecoder != null) {
            Class<? extends WebSocketSafeTypeDecoder<?>> decoderType = applyDecoder.value();
            WebSocketSafeTypeDecoder<?> decoder = ReflectionUtils.getNewInstance(decoderType);

            return decoder::decode;
        }

        Class<?> type = method.getParameterTypes()[1];
        if (TypeUtils.isAssignable(String.class, type)) {
            return frame -> new String(frame.getData(), StandardCharsets.UTF_8);
        }

        if (TypeUtils.isAssignable(Frame.class, type)) {
            return Frame::clone;
        }

        if (TypeUtils.isAssignable(BufferUtil.class, type)) {
            return Frame::getBufferUtil;
        }

        if (TypeUtils.isAssignable(ByteBuffer.class, type)) {
            return frame -> frame.getBufferUtil().getRaw();
        }

        return Frame::getData;
    }

    /**
     * Handles the frame of an incoming message.
     *
     * @param frame           The frame of the incoming message.
     * @param continueReading A flag whether the message reading should continue.
     * @since 3.4.0-SNAPSHOT
     */
    private void handleIncomingMessage(Frame frame, AtomicBoolean continueReading) {
        if (frame == null) {
            logger.warning("Received null websocket frame!");
            continueReading.set(false);
            return;
        }

        var opcode = frame.getOpcode();
        if (opcode.isUnknown()) {
            logger.warning("Received websocket frame with unknown opcode!");

            closeInternally(
                    ClosureCode.PROTOCOL_ERROR,
                    "Received unknown opcode",
                    true
            );

            continueReading.set(false);
            return;
        }

        if (!this.connected || !this.socket.isConnected()) {
            continueReading.set(false);
            return;
        }

        if (handleCloseFrame(frame)) {
            continueReading.set(false);
            return;
        }

        switch (frame.getOpcode()) {
            case PING -> {
                craftsNet.getListenerRegistry().call(new ReceivedPingMessageEvent(exchange, frame));
                return;
            }

            case PONG -> {
                craftsNet.getListenerRegistry().call(new ReceivedPongMessageEvent(exchange, frame));
                return;
            }

            case TEXT -> {
                if (Utils.isEncodingValid(frame.getData(), StandardCharsets.UTF_8)) {
                    break;
                }

                closeInternally(ClosureCode.UNSUPPORTED_PAYLOAD, "Sent byte values are not valid UTF-8", true);
                continueReading.set(false);
                return;
            }
        }

        IncomingSocketMessageEvent incomingMessageEvent = new IncomingSocketMessageEvent(exchange, frame);
        craftsNet.getListenerRegistry().call(incomingMessageEvent);
        if (incomingMessageEvent.isCancelled()) {
            return;
        }

        MiddlewareCallbackInfo callbackInfo = performForEachAvailableMiddleware(
                (info, middleware) -> middleware.handleMessageReceived(info, exchange, frame)
        );
        if (callbackInfo.isCancelled()) {
            return;
        }

        if (mappings == null || mappings.isEmpty()) {
            return;
        }

        for (PreparedMapping preparedMapping : this.preparedMappings) {
            this.handleMapping(preparedMapping, frame);
        }
    }

    /**
     * Checks if the provided frame is a close frame.
     *
     * @param frame The {@link Frame} to check.
     * @return {@code true} if the frame is a close frame, {@code false} otherwise.
     * @since 3.4.0-SNAPSHOT
     */
    private boolean handleCloseFrame(Frame frame) {
        if (!frame.getOpcode().equals(Opcode.CLOSE)) {
            return false;
        }

        byte @NotNull [] data = frame.getData();
        if (data.length <= 2) {
            return true;
        }

        closeCode = (data[0] & 0xFF) << 8 | (data[1] & 0xFF);
        closeReason = new String(Arrays.copyOfRange(data, 2, data.length));
        closeInternally(ClosureCode.NORMAL, null, false);
        return true;
    }

    /**
     * Passes a socket message frame down to one specific endpoint.
     *
     * @param prepared The {@link PreparedMapping} that should be handled.
     * @param frame    The {@link Frame} received.
     * @since 3.4.0-SNAPSHOT
     */
    private void handleMapping(PreparedMapping prepared, Frame frame) {
        try {
            EndpointMapping mapping = prepared.mapping;

            if (!(mapping.handler() instanceof SocketHandler handler)) {
                return;
            }

            Method method = mapping.method();
            transformerPerformer.setValidator(mapping.validator());

            Object[] args = new Object[prepared.pathParameters.length + 2];

            args[0] = exchange;
            args[1] = frame.getData();

            System.arraycopy(prepared.pathParameters, 0, args, 2, prepared.pathParameters.length);

            if (processRequirements(mapping, frame)) {
                return;
            }

            if (!transformerPerformer.perform(mapping.handler(), method, args)) {
                return;
            }

            if (method.getParameterCount() >= 2) {
                args[1] = prepared.parameterConverter.apply(frame);
            }

            Object result = ReflectionUtils.invokeMethod(handler, method, args);
            if (result == null || !isConnected() || !isActive()) {
                return;
            }

            sendMessage(result);
        } catch (Throwable t) {
            throw new RuntimeException(
                    "Unexpected exception whilst handling websocket mappings",
                    t
            );
        }
    }

    /**
     * Processes the requirements for a specific {@link EndpointMapping mapping}.
     *
     * @param mapping The {@link EndpointMapping} to check.
     * @param frame   The {@link Frame} representing the incoming message.
     * @return {@code true} if there is a requirement mismatch, {@code false} otherwise.
     * @since 3.5.0
     */
    private boolean processRequirements(EndpointMapping mapping, Frame frame) {
        if (!craftsNet.getRequirementRegistry().getRequirements().containsKey(WebSocketServer.class)) {
            return false;
        }

        for (var requirementLink : craftsNet.getRequirementRegistry().getRequirementMethodLinks(WebSocketServer.class)) {
            try {
                Class<? extends Annotation> requirementAnnotation = requirementLink.requirement().getAnnotation();
                if (!mapping.isPresent(requirementAnnotation)) {
                    continue;
                }

                if (!TypeUtils.isAssignable(Frame.class, requirementLink.arg())) {
                    continue;
                }

                Requirement<? super RequireAble> requirement = requirementLink.requirement();
                return !requirement.applies(frame, mapping);
            } catch (NullPointerException | AssertionError ignored) {
            }
        }

        return false;
    }

    /**
     * Creates an error log for a specific throwable
     *
     * @param t the throwable which has been thrown
     */
    private void createErrorLog(Throwable t, UUID id) {
        Json message = Json.empty().set(
                "error.message", "An unexpected exception happened whilst processing your message!"
        );

        if (craftsNet.getErrorFileCreator() != null) {
            long errorID = craftsNet.getErrorFileCreator().create(
                    t,
                    this.scheme.getName(),
                    path == null ? "" : path,
                    Map.of(
                            "Client-ID", this.exchange.id().toString()
                    )
            );
            logger.error("Error in client %s (Identifier: %s)", id, errorID);
            message.set("error.identifier", errorID);
        } else {
            logger.error("Error in client %s", id);
        }

        logger.error(t);

        if (isConnected() && isActive()) {
            sendMessage(message);
        }
    }

    /**
     * Reads the HTTP headers from the client's request.
     *
     * @return A List of Strings containing the headers from the client's request.
     * @throws IOException If an I/O error occurs while reading the headers.
     */
    private Headers readHeaders() throws IOException {
        Headers headers = new Headers();
        StringBuilder line = new StringBuilder();

        int b;
        int headerCount = 0;
        int totalBytes = 0;

        while ((b = this.reader.read()) != -1) {
            totalBytes++;

            if (totalBytes > this.maxHeaderBytes) {
                throw new HttpStatusException(HttpStatus.ClientError.BAD_REQUEST, "Headers too large");
            }

            if (b != '\n') {
                line.append((char) b);

                if (line.length() > this.maxLineLength) {
                    throw new HttpStatusException(HttpStatus.ClientError.BAD_REQUEST, "Header line too long");
                }

                continue;
            }

            if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                line.setLength(line.length() - 1);
            }

            String currentLine = line.toString();
            line.setLength(0);

            // End of headers
            if (currentLine.isEmpty()) {
                return headers;
            }

            if (path == null && currentLine.startsWith(HttpMethod.GET.name())) {
                String[] requestParts = currentLine.split(" ");
                path = requestParts[1].replaceAll("//+", "/");
                continue;
            }

            int colonIndex = currentLine.indexOf(':');
            if (colonIndex <= 0) {
                throw new HttpStatusException(HttpStatus.ClientError.BAD_REQUEST, "Invalid HTTP header");
            }

            String key = currentLine.substring(0, colonIndex);
            String value = currentLine.substring(colonIndex + 1)
                    .replaceAll("^[ \\t]+|[ \\t]+$", "");

            headers.add(key, value);

            if (++headerCount > this.maxHeaders) {
                throw new HttpStatusException(HttpStatus.ClientError.BAD_REQUEST, "Too many headers");
            }
        }

        throw new IOException("Unexpected end of stream while reading headers");
    }

    /**
     * Retrieves the registered endpoint corresponding to the given header.
     *
     * @return The corresponding list of SocketMappings if found, or null if not found.
     */
    @Nullable
    public EnumMap<ProcessPriority.Priority, List<EndpointMapping>> getEndpoint() {
        return this.mappings != null ? mappings : craftsNet.getRouteRegistry().getSocket(this);
    }

    /**
     * Sends a WebSocket handshake to the client to establish the connection.
     * The handshake includes the required headers for a WebSocket upgrade.
     */
    private void sendHandshake() {
        try {
            String concatenated = getHeader("Sec-WebSocket-Key") + WEBSOCKET_HANDSHAKE_MAGIC_TEXT;
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(concatenated.getBytes(StandardCharsets.UTF_8));

            String extensions = String.join(",", this.extensions.parallelStream().map(WebSocketExtension::getProtocolName).toList());
            String response = HttpStatus.Info.SWITCHING_PROTOCOLS.getStatusLine("HTTP/1.1")
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(hash) + "\r\n"
                    + (!extensions.isEmpty() ? "Sec-websocket-extensions: " + extensions + "\r\n" : "")
                    + "\r\n";

            this.sendMessageRaw(response.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new HttpStatusException(HttpStatus.ServerError.INTERNAL_SERVER_ERROR, "Handshake failed");
        }
    }

    /**
     * Reads a WebSocket message from the client.
     *
     * @return The message as a message, or null if the client has disconnected.
     * @throws FrameReadException If the read fails in a way the client should know.
     * @throws IOException        If an I/O error occurs while reading the message.
     */
    private Frame readMessage() throws FrameReadException, IOException {
        if (!isConnected()) {
            return null;
        }

        Frame frame = null;
        while (isConnected() && (frame == null || !frame.isFinalFrame())) {
            Frame read = Frame.read(reader, maxFrameSize);

            if (read.getOpcode().isUnknown()) {
                closeInternally(ClosureCode.PROTOCOL_ERROR, "Received unknown opcode", true);
                throw new IOException("Unknown opcode received!");
            }

            if (frame == null) {
                frame = read;
            } else {
                frame.appendFrame(read, maxMessageSize);
            }
        }

        if (frame == null || extensions.isEmpty()) {
            return frame;
        }

        for (WebSocketExtension extension : extensions) {
            frame = extension.decode(this, frame);
        }

        return frame;
    }

    /**
     * Returns the requested path from the client's headers.
     *
     * @return The requested path as a String.
     */
    public String getPath() {
        return path;
    }

    /**
     * Retrieves the value of the given header key from the client's headers.
     *
     * @param key The header key for which the value is requested.
     * @return The value of the header if found, or null if the header is not present.
     */
    public String getHeader(String key) {
        return headers.getFirst(key);
    }

    /**
     * Returns the IP address associated with this request.
     *
     * @return The IP address, possibly a proxied/forwarded IP
     */
    public String getIp() {
        return ip;
    }

    /**
     * Returns the real IP address of the sender that directly established
     * the connection.
     *
     * @return The real IP address of the connecting sender
     * @since 3.7.0
     */
    public String getConnectingIp() {
        return connectingIp;
    }

    /**
     * Returns the domain used by the connected client.
     *
     * @return The domain as a String.
     */
    public String getDomain() {
        return domain;
    }

    /**
     * Returns a List containing all the headers received from the client.
     *
     * @return A List of Strings representing the headers from the client.
     */
    public Headers getHeaders() {
        return headers;
    }

    /**
     * Returns the {@link Session} of this websocket client for storing specific data.
     *
     * @return The {@link Session} of this websocket client instance.
     */
    public Session getSession() {
        return session;
    }

    /**
     * Returns the {@link Context} of this websocket client for storing class instances
     * during the connection lifespan.
     *
     * @return The {@link Context} of this websocket client instance.
     * @since 3.6.0
     */
    public Context getContext() {
        return exchange.context();
    }

    /**
     * Returns the {@link WebSocketServer} which connected this websocket client.
     *
     * @return The {@link WebSocketServer} of this websocket client instance.
     * @since 3.6.0
     */
    public WebSocketServer getServer() {
        return exchange.server();
    }

    /**
     * Returns the {@link SocketExchange} of this websocket client.
     *
     * @return The {@link SocketExchange} of this websocket client instance.
     * @since 3.6.0
     */
    public SocketExchange getExchange() {
        return exchange;
    }

    /**
     * Returns the instance of {@link CraftsNet} bound to the websocket client.
     *
     * @return The instance of {@link CraftsNet}.
     * @since 3.6.0
     */
    public CraftsNet getCraftsNet() {
        return craftsNet;
    }

    /**
     * Returns whether fragmentation is enabled or not.
     *
     * @return true if fragmentation is enabled, false otherwise
     */
    @ApiStatus.Experimental
    public boolean fragment() {
        return fragment;
    }

    /**
     * Enable or disable fragmentation of messages send by the server.
     *
     * @param fragment true if fragmentation should be enabled, false otherwise.
     */
    @ApiStatus.Experimental
    public void setFragment(boolean fragment) {
        this.fragment = fragment;
    }

    /**
     * Returns the size which should every fragment of a frame should have.
     *
     * @return The max size of each frame.
     */
    @ApiStatus.Experimental
    public int getFragmentSize() {
        return fragmentSize;
    }

    /**
     * Sets the maximum size of each fragment of a frame.
     * Set to {@code -1} to use the servers fragment size.
     *
     * @param fragmentSize The max size of the fragments.
     */
    @ApiStatus.Experimental
    public void setFragmentSize(@Range(from = 1, to = Integer.MAX_VALUE) int fragmentSize) {
        if (fragmentSize < 1) {
            throw new IllegalArgumentException("The fragment size can not be lower than 1");
        }

        this.fragmentSize = fragmentSize;
    }

    /**
     * Sends a message to the connected WebSocket client.
     *
     * @param data The message to be sent, as it's json representation.
     */
    public void sendMessage(Json data) {
        sendMessage(data.toString());
    }

    /**
     * Sends a message to the connected WebSocket client.
     *
     * @param data The message to be sent, as it's string representation.
     */
    public void sendMessage(String data) {
        sendMessage(data.getBytes(StandardCharsets.UTF_8), Opcode.TEXT);
    }

    /**
     * Sends a {@link ByteBuffer} to the connected WebSocket client.
     *
     * @param data The {@link ByteBuffer} to be sent.
     * @throws IllegalArgumentException If the opcode is not one of: {@link Opcode#TEXT}, {@link Opcode#BINARY}
     * @since 3.7.0
     */
    public void sendMessage(ByteBuffer data) {
        this.sendMessage(data, Opcode.BINARY);
    }

    /**
     * Sends a {@link ByteBuffer} and the corresponding {@link Opcode}
     * to the connected WebSocket client.
     *
     * @param data   The {@link ByteBuffer} to be sent.
     * @param opcode The {@link Opcode} to be sent.
     * @throws IllegalArgumentException If the opcode is not one of: {@link Opcode#TEXT}, {@link Opcode#BINARY}
     * @since 3.7.0
     */
    public void sendMessage(ByteBuffer data, Opcode opcode) {
        this.sendMessage(BufferUtil.of(data), opcode);
    }

    /**
     * Sends a {@link BufferUtil} to the connected WebSocket client.
     *
     * @param data The {@link BufferUtil} to be sent.
     * @throws IllegalArgumentException If the opcode is not one of: {@link Opcode#TEXT}, {@link Opcode#BINARY}
     * @since 3.7.0
     */
    public void sendMessage(BufferUtil data) {
        this.sendMessage(data, Opcode.BINARY);
    }

    /**
     * Sends a {@link BufferUtil} and the corresponding {@link Opcode}
     * to the connected WebSocket client.
     *
     * @param data   The {@link BufferUtil} to be sent.
     * @param opcode The {@link Opcode} to be sent.
     * @throws IllegalArgumentException If the opcode is not one of: {@link Opcode#TEXT}, {@link Opcode#BINARY}
     * @since 3.7.0
     */
    public void sendMessage(BufferUtil data, Opcode opcode) {
        if (!opcode.equals(Opcode.TEXT) && !opcode.equals(Opcode.BINARY)) {
            throw new IllegalArgumentException("Wrong opcode %s only allowed %s and %s".formatted(
                    opcode, Opcode.TEXT, Opcode.BINARY
            ));
        }

        this.sendMessage(data.toByteArray(), opcode);
    }

    /**
     * Sends a message to the connected WebSocket client.
     *
     * @param data The message to be sent, as an array of bytes.
     */
    public void sendMessage(byte[] data) {
        sendMessage(data, Opcode.BINARY);
    }

    /**
     * Sends a message to the connected WebSocket client.
     * <p>
     * This method will try to parse the object to one of the following type:
     * <ul>
     *     <li>{@link String}</li>
     *     <li>{@code byte[]}</li>
     *     <li>{@link Json}</li>
     *     <li>{@link ByteBuffer}</li>
     *     <li>{@link BufferUtil}</li>
     * </ul>
     * If none of these types can be applied, the object is converted
     * into a string with {@link Object#toString()} and then sent.
     *
     * @param data The message to be sent, as an object.
     * @since 3.4.3
     */
    @SuppressWarnings("removal")
    public void sendMessage(Object data) {
        switch (data) {
            case String string -> this.sendMessage(string);
            case byte[] bytes -> this.sendMessage(bytes);
            case Json json -> this.sendMessage(json);
            case ByteBuffer buffer -> this.sendMessage(buffer);
            case BufferUtil bufferUtil -> this.sendMessage(bufferUtil);
            default -> {
                var encoders = server.getTypeEncoderRegistry();
                Class<?> type = data.getClass();
                if (encoders.hasCodec(type)) {
                    var codecLink = encoders.getLinkedCodecMethod(type);

                    if (codecLink != null) {
                        var result = ReflectionUtils.invokeMethod(codecLink.codec(), codecLink.method(), data);
                        this.sendMessage(result);
                        return;
                    }
                }

                this.sendMessage(data.toString());
            }
        }
    }

    /**
     * Sends a ping to the connected WebSocket client.
     */
    public void sendPing() {
        sendPing((byte[]) null);
    }

    /**
     * Sends a ping with the provided payload to the connected WebSocket client.
     *
     * @param message The payload as a string which should be appended
     */
    public void sendPing(String message) {
        sendPing(message.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Sends a ping with the provided payload to the connected WebSocket client.
     *
     * @param message The payload as a byte array which should be appended
     */
    public void sendPing(byte[] message) {
        sendMessage(message, Opcode.PING);
    }

    /**
     * Sends a pong to the connected WebSocket client.
     */
    public void sendPong() {
        sendPong((byte[]) null);
    }

    /**
     * Sends a pong with the provided payload to the connected WebSocket client.
     *
     * @param message The payload as a string which should be appended
     */
    public void sendPong(String message) {
        sendPong(message.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Sends a pong with the provided payload to the connected WebSocket client.
     *
     * @param message The payload as a byte array which should be appended
     */
    public void sendPong(byte[] message) {
        sendMessage(message, Opcode.PONG);
    }

    /**
     * Closes the WebSocket connection gracefully using close code {@code 1000}
     * ({@link ClosureCode#NORMAL}) without a reason.
     *
     * <p>This initiates the WebSocket closing handshake by sending a Close frame
     * to the peer.</p>
     */
    public void close() {
        close(ClosureCode.NORMAL);
    }

    /**
     * Closes the WebSocket connection gracefully using close code {@code 1000}
     * ({@link ClosureCode#NORMAL}) and the specified reason.
     *
     * <p>The reason is encoded as UTF-8 and must not exceed 123 bytes. This limit
     * is imposed by the maximum payload size of a WebSocket control frame.</p>
     *
     * @param reason the UTF-8 reason describing why the connection is being closed;
     *               may be {@code null}
     * @throws IllegalArgumentException if the UTF-8 encoded reason exceeds
     *                                  123 bytes
     */
    public void close(String reason) {
        close(ClosureCode.NORMAL, reason);
    }

    /**
     * Closes the WebSocket connection gracefully using the specified close code
     * without a reason.
     *
     * @param code the close code to send to the peer
     * @throws IllegalArgumentException if the code is not valid for use in a
     *                                  Close frame
     */
    public void close(ClosureCode code) {
        close(code, null);
    }

    /**
     * Closes the WebSocket connection gracefully using the specified close code
     * and reason.
     *
     * <p>The close code and reason are sent in the payload of a WebSocket
     * Close frame. The reason is encoded using UTF-8 and, together with the
     * two-byte close code, must fit into the 125-byte maximum payload size
     * of a WebSocket control frame.</p>
     *
     * @param code   the close code to send to the peer
     * @param reason the UTF-8 reason describing why the connection is being closed;
     *               may be {@code null}
     * @throws IllegalArgumentException if the code is not valid for use in a
     *                                  Close frame, or if the encoded reason
     *                                  exceeds 123 bytes
     */
    public void close(ClosureCode code, String reason) {
        close(code.intValue(), reason);
    }

    /**
     * Closes the WebSocket connection gracefully using the specified close code
     * without a reason.
     *
     * @param code the close code to send to the peer
     * @throws IllegalArgumentException if the code is not valid for use in a
     *                                  Close frame
     */
    public void close(@Range(from = 1000, to = 4999) int code) {
        close(code, null);
    }

    /**
     * Closes the WebSocket connection gracefully using the specified close code
     * and reason.
     *
     * <p>RFC 6455 permits close codes in the ranges 1000-2999, 3000-3999,
     * and 4000-4999 for different purposes. Codes that are reserved for
     * protocol use or that are not permitted to appear in a Close frame
     * are rejected.</p>
     *
     * <p>The reason is encoded as UTF-8. Since a Close frame is a WebSocket
     * control frame and its payload is limited to 125 bytes, the encoded
     * reason must not exceed 123 bytes after the two-byte close code.</p>
     *
     * @param code   the close code to send to the peer
     * @param reason the UTF-8 reason describing why the connection is being closed;
     *               may be {@code null}
     * @throws IllegalArgumentException if the close code is invalid or reserved
     *                                  for internal use, or if the UTF-8 encoded
     *                                  reason exceeds 123 bytes
     */
    public void close(@Range(from = 1000, to = 4999) int code, String reason) {
        ClosureCode.validateCloseCode(code);

        byte[] reasonBytes = reason == null
                ? new byte[0]
                : reason.getBytes(StandardCharsets.UTF_8);

        if (reasonBytes.length > 123) {
            throw new IllegalArgumentException(
                    "Close reason must not exceed 123 UTF-8 bytes!"
            );
        }

        closeInternally(code, reasonBytes, true);
    }

    /**
     * Closes the client internally with a pre-defined close code and a reason.
     *
     * @param code   The pre-defined close code.
     * @param reason The reason why the client has been closed.
     */
    private void closeInternally(ClosureCode code, String reason, boolean closeByServer) {
        byte[] reasonBytes = reason == null
                ? new byte[0]
                : reason.getBytes(StandardCharsets.UTF_8);
        closeInternally(code.intValue(), reasonBytes, closeByServer);
    }

    /**
     * Closes the WebSocket connection internally.
     *
     * @param code          the close code
     * @param reasonBytes   the UTF-8 encoded close reason
     * @param closeByServer whether the close was initiated by the server
     */
    private void closeInternally(int code, byte[] reasonBytes, boolean closeByServer) {
        byte[] data = new byte[2 + reasonBytes.length];

        data[0] = (byte) (code >>> 8);
        data[1] = (byte) code;

        System.arraycopy(reasonBytes, 0, data, 2, reasonBytes.length);

        sendMessage(data, Opcode.CLOSE);

        this.closeCode = code;
        this.closeReason = reasonBytes.length == 0
                ? null
                : new String(reasonBytes, StandardCharsets.UTF_8);
        this.closeByServer = closeByServer;
    }

    /**
     * Sends a message with a specific control byte to the connected WebSocket client.
     *
     * @param data   The message to be sent, as a byte array.
     * @param opcode The byte used to control the message flow.
     */
    public void sendMessage(byte[] data, Opcode opcode) {
        if (!isConnected()) {
            throw new IllegalStateException("The websocket connection has already been closed!");
        }

        if (writer == null) {
            throw new IllegalStateException("The websocket writer has already been closed!");
        }

        try {
            if (data == null || data.length == 0) {
                byte[] subject = new byte[2];
                subject[0] = (byte) (0x80 | opcode.byteValue());

                this.sendMessageRaw(subject);
                return;
            }

            Frame frame = new Frame(true, false, false, false, false, opcode, data);

            OutgoingSocketMessageEvent event = new OutgoingSocketMessageEvent(exchange, frame);
            if (!opcode.equals(Opcode.CLOSE) && !opcode.equals(Opcode.CONTINUATION)) {
                craftsNet.getListenerRegistry().call(event);
                if (event.isCancelled()) {
                    return;
                }

                MiddlewareCallbackInfo callbackInfo = performForEachAvailableMiddleware(
                        (info, middleware) -> middleware.handleMessageSent(info, exchange, frame)
                );
                if (callbackInfo.isCancelled()) {
                    return;
                }
            }

            Frame subject = event.getFrame();
            for (WebSocketExtension extension : this.extensions) {
                subject = extension.encode(this, subject);
            }

            if (fragment()) {
                Collection<Frame> frames = subject.fragmentFrame(getFragmentSize());
                this.sendMessageFrames(frames.toArray(Frame[]::new));
                return;
            }

            this.sendMessageFrames(subject);
        } catch (SocketException ignored) {
        } catch (IOException e) {
            disconnect();
            throw new RuntimeException(e);
        }
    }

    /**
     * Sends specific message {@link Frame frames} to the client.
     *
     * @param frames An array of {@link Frame frames} that should be sent.
     * @throws IOException If an IO error occurs while sending the frame.
     * @since 3.4.0-SNAPSHOT
     */
    private void sendMessageFrames(Frame... frames) throws IOException {
        synchronized (this.writerLock) {
            for (Frame frame : frames) {
                frame.write(this.writer);
            }
        }
    }

    /**
     * Thread safe wrapper for sending bytes to the client.
     *
     * @param data The bytes that should be sent.
     * @throws IOException If an IO error occurs while sending the bytes.
     * @since 3.4.0-SNAPSHOT
     */
    private void sendMessageRaw(byte[] data) throws IOException {
        synchronized (this.writerLock) {
            this.writer.write(data);
        }
    }

    /**
     * Returns whether the websocket runnable has been started.
     *
     * @return True if the websocket runnable was started, false otherwise
     */
    public boolean isActive() {
        return active;
    }

    /**
     * Returns whether the web socket is still connected or the connection has been closed / failed.
     *
     * @return True if the websocket is connected, false otherwise or if the connection failed
     */
    public boolean isConnected() {
        if (this.socket == null || this.writer == null || this.reader == null) {
            return false;
        }

        return this.connected && this.socket.isConnected();
    }

    /**
     * Disconnects the client with an http payload.
     * Can only be used before invoking {@link #sendHandshake()}.
     * The body is retrieved by invoking {@link HttpStatus#getReason()}.
     *
     * @param status The {@link HttpStatus} to send.
     */
    private void disconnectHttp(HttpStatus status) {
        this.disconnectHttp(status, status.getReason());
    }

    /**
     * Disconnects the client with an http payload.
     * Can only be used before invoking {@link #sendHandshake()}.
     *
     * @param status The {@link HttpStatus} to send.
     * @param body   The body to send.
     */
    private void disconnectHttp(HttpStatus status, String body) {
        try {
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            String headers = status.getStatusLine("HTTP/1.1") +
                    "Content-Type: text/plain; charset=UTF-8\r\n" +
                    "Content-Length: " + bodyBytes.length + "\r\n" +
                    "Connection: close\r\n" +
                    "\r\n";

            writer.write(headers.getBytes(StandardCharsets.UTF_8));
            writer.write(bodyBytes);
            writer.flush();

            disconnect();
        } catch (IOException e) {
            throw new RuntimeException("Could not disconnect http upgrade request", e);
        }
    }

    /**
     * Disconnects the WebSocket client and performs necessary cleanup operations.
     * This method triggers the ClientDisconnectEvent before closing the socket and removing the client from the server.
     */
    protected synchronized void disconnect() {
        if (!this.connected && !socket.isConnected()) {
            return;
        }

        if (reader == null || writer == null) {
            return;
        }

        try {
            reader.close();
            reader = null;
            writer.close();
            writer = null;

            if (socket != null) {
                socket.close();
            }

            if (exchange != null) {
                craftsNet.getListenerRegistry().call(new ClientDisconnectEvent(exchange, closeCode, closeReason, closeByServer));
            }

            if (!closeByServer && this.connected) {
                logger.warning("%s disconnected abnormal: The underlying tcp connection has been killed", ip);
            } else if (!closeByServer && !ClosureCode.isGraceful(closeCode)) {
                logger.warning(
                        "%s disconnected abnormal (Code: %s)%s",
                        ip, closeCode,
                        closeReason != null && !closeReason.isEmpty() ? ": " + closeReason : ""
                );
            } else {
                logger.info("%s disconnected", ip);
            }

            performForEachAvailableMiddleware(
                    (info, middleware) -> middleware.handleDisconnect(info, exchange)
            );

            headers = null;
            mappings = null;
            transformerPerformer.clearCache();
            session.clear();
            extensions.clear();

            if (this.exchange != null) {
                exchange.close();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            server.remove(this);
            this.connected = false;
        }
    }

    /**
     * Executes the given {@link BiConsumer} for all available
     * {@link WebsocketMiddleware} instances, including:
     * <ul>
     *   <li>Globally registered middlewares from
     *       {@link MiddlewareRegistry#getMiddlewares(Class)} for {@link WebSocketServer}.</li>
     *   <li>Middlewares defined in {@link EndpointMapping EndpointMappings}
     *       via {@link EndpointMapping#middlewares()}.</li>
     * </ul>
     *
     * @param consumer The operation to be applied to each {@link WebsocketMiddleware}.
     * @return A new {@link MiddlewareCallbackInfo} instance serving as callback context.
     * @since 3.5.3
     */
    private MiddlewareCallbackInfo performForEachAvailableMiddleware(BiConsumer<MiddlewareCallbackInfo, WebsocketMiddleware> consumer) {
        MiddlewareCallbackInfo callbackInfo = new MiddlewareCallbackInfo();

        craftsNet.getMiddlewareRegistry().getMiddlewares(WebSocketServer.class).forEach(middleware -> {
            if (middleware instanceof WebsocketMiddleware websocketMiddleware) {
                consumer.accept(callbackInfo, websocketMiddleware);
            }
        });

        if (this.mappings != null) {
            this.mappings.values().forEach(mappingList -> mappingList.forEach(
                    mapping -> mapping.middlewares().forEach(
                            middleware -> {
                                if (middleware instanceof WebsocketMiddleware websocketMiddleware) {
                                    consumer.accept(callbackInfo, websocketMiddleware);
                                }
                            })
            ));
        }

        return callbackInfo;
    }

}

