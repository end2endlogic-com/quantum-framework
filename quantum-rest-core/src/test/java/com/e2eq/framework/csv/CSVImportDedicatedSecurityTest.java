package com.e2eq.framework.csv;

import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.UserGroupRepo;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CSVImportDedicatedSecurityTest {
    @Test void directCsvRejectsCrossRealmAccessBeforeRepositoryWrite() {
        var error = assertThrows(WebApplicationException.class, () -> new CSVImportHelper().importCSV(
                new CredentialRepo(), csv("realmRegEx\n.*\n"), ',', '"', true,
                List.of("realmRegEx"), StandardCharsets.UTF_8, false, "QUOTE_WHERE_ESSENTIAL", row -> fail("must refuse request")));
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT"));
    }
    @Test void directCsvRejectsSystemRoleBeforeRepositoryWrite() {
        var error = assertThrows(WebApplicationException.class, () -> new CSVImportHelper().importCSV(
                new UserGroupRepo(), csv("roles\nSYSTEM\n"), ',', '"', true,
                List.of("roles[0]"), StandardCharsets.UTF_8, false, "QUOTE_WHERE_ESSENTIAL", row -> fail("must refuse request")));
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
    }
    @Test void directCsvRejectsAdminMembershipGrantBeforeRepositoryWrite() {
        var error = assertThrows(WebApplicationException.class, () -> new CSVImportHelper().importCSV(
                new com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo(), csv("roles\nadmin\n"), ',', '"', true,
                List.of("roles[0]"), StandardCharsets.UTF_8, false, "QUOTE_WHERE_ESSENTIAL", row -> fail("must refuse request")));
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        assertTrue(error.getResponse().getEntity().toString().contains("/security/admin-role"));
    }
    @Test void previewAndProfilePreviewRejectReservedValues() {
        var helper = new CSVImportHelper();
        helper.objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        helper.importProfileService = new com.e2eq.framework.imports.service.ImportProfileService();
        var preview = assertThrows(WebApplicationException.class, () -> helper.analyzeCSV(
                new CredentialRepo(), csv("realmRegEx\n.*\n"), ',', '"', true,
                List.of("realmRegEx"), StandardCharsets.UTF_8, false, "QUOTE_WHERE_ESSENTIAL"));
        assertEquals(400, preview.getResponse().getStatus());
        var profile = assertThrows(WebApplicationException.class, () -> helper.analyzeCSVWithProfile(
                new CredentialRepo(), csv("realmRegEx\n.*\n"), null, List.of("realmRegEx"), "realm"));
        assertEquals(400, profile.getResponse().getStatus());
    }
    @Test void commitRevalidatesPreviouslyPreparedSession() throws Exception {
        var model = new com.e2eq.framework.model.security.UserGroup(); model.setRoles(List.of("system"));
        var row = new CSVImportHelper.ImportRowResult<com.e2eq.framework.model.security.UserGroup>();
        row.setRecord(model); row.setIntent(CSVImportHelper.Intent.INSERT);
        String id = "reserved-input-session";
        var session = new CSVImportHelper.ImportSession<>(id, com.e2eq.framework.model.security.UserGroup.class, List.of(row));
        var field = CSVImportHelper.class.getDeclaredField("MEMORY_SESSIONS"); field.setAccessible(true);
        var sessions = (java.util.Map<String, CSVImportHelper.ImportSession<?>>) field.get(null);
        sessions.put(id, session);
        try {
            var error = assertThrows(WebApplicationException.class, () -> new CSVImportHelper().commitImport(id, new UserGroupRepo()));
            assertEquals(400, error.getResponse().getStatus());
            assertTrue(error.getResponse().getEntity().toString().contains("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
            assertEquals("READY", session.getStatus());
        } finally { sessions.remove(id); }
    }
    @Test void csvFullRecordUpdateKeepsStoredAdminButRefusesRemoval() {
        var repo = org.mockito.Mockito.mock(com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo.class);
        var stored = new com.e2eq.framework.model.security.UserRealmRole(); stored.setRefName("member"); stored.setRoles(List.of("user", "admin"));
        org.mockito.Mockito.when(repo.getPersistentClass()).thenReturn(com.e2eq.framework.model.security.UserRealmRole.class);
        org.mockito.Mockito.when(repo.findByRefName("member")).thenReturn(java.util.Optional.of(stored));
        org.mockito.Mockito.when(repo.getListFromRefNames(List.of("member"))).thenReturn(List.of(stored));
        var helper = new CSVImportHelper(); helper.validator = org.mockito.Mockito.mock(jakarta.validation.Validator.class);
        var result = helper.importCSV(repo, csv("refName,first,second,third\nmember,user,admin,viewer\n"), ',', '"', true,
                List.of("refName", "roles[0]", "roles[1]", "roles[2]"), StandardCharsets.UTF_8, false,
                "QUOTE_WHERE_ESSENTIAL", row -> fail("unexpected import failure"));
        assertEquals(1, result.getImportedCount());
        org.mockito.Mockito.verify(repo).save(org.mockito.ArgumentMatchers.<java.util.List<com.e2eq.framework.model.security.UserRealmRole>>any());
        assertThrows(WebApplicationException.class, () -> helper.importCSV(repo, csv("refName,roles\nmember,user\n"), ',', '"', true,
                List.of("refName", "roles[0]"), StandardCharsets.UTF_8, false,
                "QUOTE_WHERE_ESSENTIAL", row -> fail("must reject removal")));
    }
    static ByteArrayInputStream csv(String value) { return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)); }
}
