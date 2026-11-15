# Implementation plan

## Milestone 0 - Basic network components and Kof agent learning

1. A linux app which load services and orchestrate them. It must start with a etcd client, at boot it connects and
it keep reading and writing some things so we can validate accordingly. Use the current gRPC Client implementation.
2. A gRPC API which have a health endpoint, a configure one and a register one. Besides health, configure and register returns ok always
3. Creates the gRPC server to serve the API and put load balancer in front of it. Use our current gRPC implementation, and define basic protos for each endpoint just as an example
4. Document how to start the box, how to configure etcd endpoint on it and how we can access the API
5. Create a separable executable which has a gRPC client and connects to box API

## Milestone 1 — Workers can join

One Control Plane process and one agent on another machine. The worker connects, registers, sends health reports, and reconnects automatically after the connection drops.

Success: worker-01 appears in the Control Plane registry and transitions to Offline when disconnected.

## Milestone 2 — End-to-end application works

Deploy the backend on two independent workers and route requests through one gateway. Start with public read endpoints and a test-only authorized write path on trusted workers.

Success: the same API hostname serves requests from both workers, and persisted application data remains consistent.

## Milestone 3 — The platform self-recovers

Add the third worker, health-based routing, disconnection detection, durable state, and replica recovery.

Success: disconnect any worker and subsequent requests continue through a healthy one without manual reconfiguration.

## Milestone 4 — Ready for controlled external contributors

Deploy HA services, enforce node identity and authorization, test failure scenarios, and expose essential metrics.

Success: an approved contributor can join from outside your infrastructure, while a revoked or unauthorized node cannot access trusted services.