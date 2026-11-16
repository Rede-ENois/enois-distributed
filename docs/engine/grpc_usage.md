# Using the gRPC module from Kof

Applications import `engine.grpc` and exchange serialized protobuf `Byte[]`
values. For a standalone example, add one complete example below as
`src/Main.kf`, then use the dedicated compile/launch commands in the
[runtime instructions](grpc_dependencies.md#run-an-application). Keep shared `src`
free of entry points when building the included `apps` modules.
Use one example at a time: a Kof source directory can contain only one `main()`.

## Call a local server

This complete example starts a server on an ephemeral port, calls it through a
reusable client, reads a structured response, and releases both resources. An
empty byte array represents a default protobuf message only when that is valid
for the service's schema; the echo handler here simply returns the input bytes.

```kof
import engine.grpc
import engine.grpc.GrpcResponse

main() {
    var server = grpcServerPlaintext(0)
    server.handle("example.Echo/Echo", (request: Byte[]) -> request)
    server.handleResponse("example.Echo/Denied",
        (request: Byte[]) -> GrpcResponse(7, "access denied", new Byte[0]))
    try {
        server.start()

        var client = grpcPlaintext("127.0.0.1", server.port())
        try {
            var reply = client.unary("example.Echo/Echo", new Byte[0], 3000L,
                mapOf("x-request-id", "example-1"))
            assert(reply.ok(), "echo must succeed")
            assert(reply.payload.length == 0)

            var denied = client.unary("example.Echo/Denied", new Byte[0])
            assert(denied.code == 7)
            println("RPC status: " + denied.code + ": " + denied.description)
        } finally {
            client.close()
        }
    } finally {
        server.close()
    }
}
```

Use record field access for `reply.code`, `reply.description`, and `reply.payload`;
`reply.ok()` is a method. Import a record or enum explicitly when naming its type
or constructor, as with `engine.grpc.GrpcResponse` and `engine.grpc.GrpcBalance`.
Register the handler lambdas outside `try/finally` to avoid the Kof 0.7.0 compiler
limitation described in [attention points](grpc_attention_points.md#concurrency-and-kof-interop).

## Encode application messages

The module does not convert strings, JSON, or application records into protobuf.
Use generated protobuf classes or a small Java codec with top-level methods such
as `byte[] encode(String value)` and `String decode(byte[] payload)`. Kof's
`Byte[]` crosses the Java boundary as `byte[]`. Put production Java helpers under
`src/interop` so Maven compiles them before Kof.

For a working codec reference, see
[GrpcProbe.java](../../tests/interop/engine/grpc/testing/GrpcProbe.java), which uses
`StringValue.of(text).toByteArray()` and `StringValue.parseFrom(payload).getValue()`.
That class is a test fixture. Production codec examples are
[ProtoCodec.java](../../src/interop/box/ProtoCodec.java) and
[NodeCodec.java](../../src/interop/internal/control/NodeCodec.java); Maven already generates
message classes from `proto` and includes the protobuf runtime.
Use the exact full method name declared by the peer, for example
`example.Echo/Echo`; a Kof package rename does not rename the wire service.

## Handle errors

Remote gRPC and transport failures return a `GrpcResponse`; inspect `ok()` and
`code` before decoding the payload. Local invalid input throws a string beginning
with `GRPC001`; operations on closed resources or invalid lifecycle transitions
throw `GRPC002`. Credential file and server bind errors can also throw during
setup. Catch setup failures around construction or `start()` rather than expecting
all errors to become a response.

This complete example deliberately triggers validation before dispatch:

```kof
import engine.grpc

main() {
    var client = grpcPlaintext("127.0.0.1", 50051)
    try {
        try {
            client.unary("invalid-method", new Byte[0])
        } catch (String error) {
            assert(error.startsWith("GRPC001"))
            println(error)
        }
    } finally {
        client.close()
    }
}
```

Common response codes are OK (0), CANCELLED (1), UNKNOWN (2), DEADLINE_EXCEEDED
(4), PERMISSION_DENIED (7), RESOURCE_EXHAUSTED (8), UNIMPLEMENTED (12), UNAVAILABLE
(14), and UNAUTHENTICATED (16). See the
[status mapping details](grpc_attention_points.md#status-mapping); FAILED_PRECONDITION (9) is preserved.

## Choose credentials

| Purpose | Factory and argument order |
| --- | --- |
| Plaintext client | `grpcPlaintext(host, port)` |
| TLS client using system roots | `grpcTls(host, port)` |
| TLS client using a trust bundle | `grpcTls(host, port, trustPem)` |
| Mutual TLS client | `grpcMtls(host, port, trustPem, certificatePem, keyPem)` |
| Plaintext server | `grpcServerPlaintext(port)` |
| TLS server | `grpcServerTls(port, certificatePem, keyPem)` |
| Mutual TLS server | `grpcServerMtls(port, certificatePem, keyPem, trustPem)` |

The following complete example requires `certs/ca.pem`, `certs/server.pem`,
`certs/server.key`, `certs/client.pem`, and `certs/client.key`. The server
certificate must cover `localhost`, and both identities must be trusted by the CA.
Use PEM certificate chains and unencrypted PKCS#8 private keys.

```kof
import engine.grpc

main() {
    var server = grpcServerMtls(0,
        "certs/server.pem", "certs/server.key", "certs/ca.pem")
    server.handle("example.Echo/Echo", (request: Byte[]) -> request)
    try {
        server.start()
        var client = grpcMtls("localhost", server.port(),
            "certs/ca.pem", "certs/client.pem", "certs/client.key")
        try {
            assert(client.unary("example.Echo/Echo", new Byte[0]).ok())
        } finally {
            client.close()
        }
    } finally {
        server.close()
    }
}
```

Plaintext is an explicit option for local development. TLS verifies certificates
and host names; mutual TLS also requires a trusted client identity. Files are
loaded at construction, so replace the owning object after certificate rotation.

## Balance calls across backends

This complete example creates two backend servers and routes requests through a
balancer. Configuration occurs before `start()`. Use the target report to inspect
eligibility and traffic counts.

```kof
import engine.grpc
import engine.grpc.GrpcBalance
import engine.grpc.GrpcTargetReport

main() {
    var alpha = grpcServerPlaintext(0)
    var beta = grpcServerPlaintext(0)
    var balancer = grpcLoadBalancerPlaintext(0)
    alpha.handle("example.Echo/Echo", (request: Byte[]) -> request)
    beta.handle("example.Echo/Echo", (request: Byte[]) -> request)
    try {
        alpha.start()
        beta.start()

        balancer.target("alpha", "127.0.0.1", alpha.port(), 3)
        balancer.target("beta", "127.0.0.1", beta.port(), 1)
        balancer.route("example.Echo/Echo")
        balancer.balance(GrpcBalance.ROUND_ROBIN)
        balancer.timeout(2000)
        balancer.ejectAfter(2)
        balancer.cooldown(5000)
        balancer.start()

        var client = grpcPlaintext("127.0.0.1", balancer.port())
        try {
            for (var call in listOf(1, 2, 3, 4)) {
                assert(client.unary("example.Echo/Echo", new Byte[0]).ok())
            }
            for (var report in balancer.targets()) {
                println(report.name + ": successes=" + report.successes)
            }
        } finally {
            client.close()
        }
    } finally {
        balancer.close()
        alpha.close()
        beta.close()
    }
}
```

The sequential calls above produce 3 successes for alpha and 1 for beta. Select
`GrpcBalance.LEAST_INFLIGHT` to choose by current calls in flight instead; this
policy ignores weights.

Front-door factories are `grpcLoadBalancerPlaintext(port)`,
`grpcLoadBalancerTls(port, certificatePem, keyPem)`, and
`grpcLoadBalancerMtls(port, certificatePem, keyPem, trustPem)`. Configure each
backend independently using these methods, which all return the balancer:

| Method | Backend connection |
| --- | --- |
| `target(name, host, port, weight)` | Plaintext |
| `targetTls(name, host, port, weight)` | TLS using system roots |
| `targetTls(name, host, port, weight, trustPem)` | TLS using an explicit CA bundle |
| `targetMtls(name, host, port, weight, trustPem, certificatePem, keyPem)` | Mutual TLS using the balancer's backend identity |

After `start()`, optionally call
`balancer.healthChecks("example.Echo/Echo", 1000)` if every target implements
that method and accepts an empty request. The minimum interval is 100 ms and only
one prober can run. A standard health service method can be used, but the current
prober checks RPC status only and does not decode SERVING from the response.

## API constraints

`unary(method, payload)` uses a 5000 ms deadline and empty metadata. The explicit
overload is `unary(String method, Byte[] payload, Long timeoutMs,
Map<String, String> headers)`; use a `Long` literal such as `3000L`. Balancer
`timeout`, `ejectAfter`, and `cooldown` take `Int` values and return the balancer.
Timeout must be positive, the ejection threshold at least 1, cooldown nonnegative,
and target weight at least 1.

Client and target ports range from 1 to 65535. Listening ports range from 0 to
65535; 0 asks the operating system for a free port, reported by `port()` after
startup. `handle` and `handleResponse` return the server for chaining; `start()`
returns no value. `port()` and `close()` are available on servers and balancers;
the client exposes `unary` and `close`. See the
[attention points](grpc_attention_points.md) for metadata rules, limits, lifecycle,
and what close can guarantee.
