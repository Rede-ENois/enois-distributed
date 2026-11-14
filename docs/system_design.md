# É Nóis Distributed Backend System - System Design

- gRPC based system. All control plane nodes serves the gRPC API
- Node clients will access the API through a gRPC Proxy Load Balancer
- Control Plane need to run some services which could use a Consensus Algorithm
    - gRPC LB, DNS, etc...
- Data Plane uses the similar arch from Control Plane, but it just deal with data
    - DB Writer
    - Secrets and Config load and write
    - Log controlling (maybe)
- To ensure the Consensus algorithm work, we need 3+ nodes on Data Plane
- CP and DP will keep in sync by ETCD
- Workers will only have access the gRPC API