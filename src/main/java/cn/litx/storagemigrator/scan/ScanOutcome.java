package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.model.RecordRef;

/**
 * Outcome of scanning one record: a hit, a non-hit, a record that disappeared
 * between listing and fetch, or a read error.
 */
public record ScanOutcome(RecordRef record, ScannedRecord hit, boolean absent,
    String errorMessage) {

    public static ScanOutcome hit(ScannedRecord scanned) {
        return new ScanOutcome(scanned.record(), scanned, false, null);
    }

    public static ScanOutcome noHit(RecordRef record) {
        return new ScanOutcome(record, null, false, null);
    }

    public static ScanOutcome absent(RecordRef record) {
        return new ScanOutcome(record, null, true, null);
    }

    public static ScanOutcome error(RecordRef record, String message) {
        return new ScanOutcome(record, null, false, message);
    }

    public boolean failed() {
        return errorMessage != null;
    }

    public boolean hasHit() {
        return hit != null;
    }
}
