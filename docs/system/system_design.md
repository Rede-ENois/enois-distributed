# É Nóis Distributed Backend System - System Design

## Assumptions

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

## Refinements

### Control Plane responsabilities

| Component                 | Purpose                                                           |
| ------------------------  | ----------------------------------------------------------------- |
| Node Manager	            | Registration, identities, enrollment, health, disconnection       |
| Deployment Controller     | Backend installation, versions, updates, rollback                 |
| Routing Controller        | Determines which nodes are eligible to serve requests             |
| Configuration Manager     | Publishes application configuration and policy revisions          |
| Cluster Coordinator       | Leader election, high availability, desired state through etcd    |
| Security Manager          | Certificate lifecycle, node authorization, isolation policies     |        


### MVP boundary

- [ ] A single application backend and versioned distribution artifact
- [ ] A worker agent with outbound gRPC control connection
- [ ] Multiple HA Control Plane replicas using etcd
- [ ] Central registration, health, and reconciliation
- [ ] A trusted Data Access API and authoritative database
- [ ] A gateway for routing incoming REST requests to workers
- [ ] Explicit worker trust and authorization policies
- [ ] An observability pipeline for workers and trusted services