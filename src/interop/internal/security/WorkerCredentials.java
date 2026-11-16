package internal.security;

import control.protocol.WorkerToken;

/** The standalone file store and the cluster's etcd-backed store share a contract. */
public interface WorkerCredentials {
    WorkerToken issue(String nodeId);
    boolean valid(String nodeId, String token);
}
