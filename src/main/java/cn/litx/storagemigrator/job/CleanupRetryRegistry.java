package cn.litx.storagemigrator.job;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Single-JVM registry of jobs whose {@code CLEANUP_RETRY} loop is currently
 * running in this process. The background lock patrol consults it so a
 * long-running cleanup lock is never treated as stale while its loop is alive.
 */
@Service
public class CleanupRetryRegistry {

    /** Process-wide (see {@link JobPauseCoordinator}) so duplicate bean instances coordinate. */
    private static final Set<String> activeJobs = ConcurrentHashMap.newKeySet();

    public boolean register(String jobName) {
        return jobName != null && activeJobs.add(jobName);
    }

    public void unregister(String jobName) {
        if (jobName != null) {
            activeJobs.remove(jobName);
        }
    }

    public boolean isActive(String jobName) {
        return jobName != null && activeJobs.contains(jobName);
    }

    public Set<String> activeJobs() {
        return Set.copyOf(activeJobs);
    }
}
