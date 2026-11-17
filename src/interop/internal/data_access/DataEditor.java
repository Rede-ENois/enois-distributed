package internal.data_access;
import runtime.protocol.*;
public final class DataEditor {
    private final DataState.Builder state;
    public DataEditor(DataState initial){state=initial.toBuilder().setSchemaVersion(1);}
    public void record(DataRecord r){var all=state.getRecordsList().stream().filter(v->!v.getKey().equals(r.getKey())).toList();state.clearRecords().addAllRecords(all).addRecords(r);state.setRecordSequence(Math.max(state.getRecordSequence(),r.getVersion()));}
    public void remove(String key){var all=state.getRecordsList().stream().filter(v->!v.getKey().equals(key)).toList();state.clearRecords().addAllRecords(all);}
    public void job(Job j){var all=state.getJobsList().stream().filter(v->!v.getId().equals(j.getId())).toList();state.clearJobs().addAllJobs(all).addJobs(j);}
    public void object(MediaObject o){var all=state.getObjectsList().stream().filter(v->!v.getKey().equals(o.getKey())).toList();state.clearObjects().addAllObjects(all).addObjects(o);}
    public void fence(WorkerFence f){var all=state.getFencesList().stream().filter(v->!v.getNodeId().equals(f.getNodeId())).toList();state.clearFences().addAllFences(all).addFences(f);}
    public byte[] bytes(){return state.build().toByteArray();}
}
