# gRPC engine module

`engine.grpc` provides a JVM unary gRPC client, server, and application load
balancer. Applications supply serialized protobuf bytes and full method names;
the module owns connections, deadlines, credentials, dispatch, and status handling.

Start with the [usage guide](grpc_usage.md) for runnable Kof examples. Read the
[attention points](grpc_attention_points.md) before integrating authentication,
health checks, or shutdown into a service.

| Document | Contents |
| --- | --- |
| [Architecture](grpc_architecture.md) | Request flow, source layout, Java boundary, balancing, and health tracking |
| [Dependencies and validation](grpc_dependencies.md) | Toolchain, Maven dependencies, build outputs, runtime setup, and tests |
| [Usage guide](grpc_usage.md) | Imports, client calls, handlers, TLS, load balancing, and target reports |
| [Attention points](grpc_attention_points.md) | Limits, concurrency, forwarding behavior, current implementation gaps, and troubleshooting |

The implementation lives in [src/engine/grpc](../../src/engine/grpc) with Java
shims in [src/interop/engine/grpc](../../src/interop/engine/grpc). It supports
unary calls with standard gRPC peers. Streaming, generated service stubs,
automatic protobuf encoding, service discovery, and control-plane authorization
are outside the current module.
