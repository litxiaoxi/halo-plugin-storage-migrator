package cn.litx.storagemigrator.scan;

import cn.litx.storagemigrator.model.RecordRef;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Read-only scan result of one extension record.
 */
public record ScannedRecord(RecordRef record, String displayLabel, String permalink,
    List<FieldHit> fields, int totalReplacements) {

    public ScannedRecord {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    public Set<String> attachmentNames() {
        var names = new LinkedHashSet<String>();
        for (var field : fields) {
            if (field.attachmentNames() != null) {
                names.addAll(field.attachmentNames());
            }
        }
        return names;
    }

    public boolean matched() {
        return totalReplacements > 0 && !fields.isEmpty();
    }
}
