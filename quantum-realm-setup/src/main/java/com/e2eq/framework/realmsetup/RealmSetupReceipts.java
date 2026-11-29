package com.e2eq.framework.realmsetup;

import java.util.List;

/**
 * Where a completed setup is recorded: one receipt per realm and application, holding the
 * application version that set it up. A receipt for another version does not count, so an
 * upgrade sets every realm up again on its first request.
 */
public interface RealmSetupReceipts {

    /** Whether {@code realm} holds a receipt for {@code applicationId} at {@code version}. */
    boolean has(String realm, String applicationId, String version);

    /** Records that {@code realm} was set up for {@code applicationId} at {@code version}. */
    void record(String realm, String applicationId, String version, List<String> steps);
}
