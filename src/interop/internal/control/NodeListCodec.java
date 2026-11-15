package internal.control;

import control.protocol.ListNodesResponse;
import control.protocol.Node;
import java.io.IOException;

/** One builder per inspection call; no shared registry state lives in Java. */
public final class NodeListCodec {
    private final ListNodesResponse.Builder builder = ListNodesResponse.newBuilder();
    public void add(byte[] node) throws IOException { builder.addNodes(Node.parseFrom(node)); }
    public byte[] bytes() { return builder.build().toByteArray(); }
}
