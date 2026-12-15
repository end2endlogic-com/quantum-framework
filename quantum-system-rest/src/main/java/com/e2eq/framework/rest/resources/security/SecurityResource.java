package com.e2eq.framework.rest.resources.security;


import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.persistent.morphia.RealmRepo;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.UserManagement;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.rest.models.*;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.model.securityrules.SecurityCheckException;
import com.e2eq.framework.model.security.ApplicationRegistration;
import com.e2eq.framework.rest.requests.CreateUserRequest;
import com.e2eq.framework.rest.services.AuthCredentialService;
import com.e2eq.framework.rest.services.AuthLoginService;

import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.persistent.morphia.ApplicationRegistrationRequestRepo;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.UserProfileRepo;
import com.e2eq.framework.util.SecurityUtils;
import com.e2eq.framework.rest.responses.RestSecurityError;

import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.model.auth.provider.jwtToken.TokenUtils;
import com.e2eq.framework.util.ValidateUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.logging.Log;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.jwt.auth.principal.JWTParser;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.eclipse.microprofile.openapi.annotations.OpenAPIDefinition;
import org.eclipse.microprofile.openapi.annotations.info.Info;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.io.IOException;
import java.io.StringWriter;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Supplier;

@OpenAPIDefinition(
        tags = {
                @Tag(name = "area", description = "Security")
        },
        info = @Info(
                title = "Core Auth Security API",
                version = "0.0.1"
        )
)
@Path("/security")
@FunctionalMapping(area = "SECURITY", domain = "CREDENTIAL_USERID_PASSWORD")
@Tag(name = "security", description = "Operations related to security")
@RequestScoped
public class SecurityResource {
    @Inject
    SecurityIdentity securityIdentity;

    @Inject
    AuthProviderFactory authProviderFactory;

    @Inject
    ApplicationRegistrationRequestRepo registrationRepo;

    @Inject
    CredentialRepo credentialRepo;

    @Inject
    UserProfileRepo userProfileRepo;

    @Inject
    RealmRepo realmRepo;

    @Inject
    SecurityUtils securityUtils;

    @Inject
    ObjectMapper objectMapper;


    @Inject
    JsonWebToken jwt;

    @Inject
    Validator validator;

    @Inject
    JWTParser parser;

    @Inject
    EnvConfigUtils envConfigUtils;

    @Inject
    AuthLoginService authLoginService;

    @Inject
    AuthCredentialService authCredentialService;

    @ConfigProperty(name = "mp.jwt.verify.issuer")
    protected String issuer;

    @ConfigProperty(name = "com.b2bi.jwt.duration")
    protected long tokenDuration;

    @ConfigProperty(name = "quantum.security.anonymous-registration-application", defaultValue = "quantum-auth")
    protected String anonymousRegistrationApplication;

    private <T> T withAnonymousRegistrationAccess(String action, Supplier<T> supplier) {
        var principal = SecurityCallScope.anonymous(
                envConfigUtils.getSystemRealm(),
                securityUtils.getSystemDataDomain(),
                "anonymous-registration",
                anonymousRegistrationApplication);
        var resource = SecurityCallScope.resource(
              principal,
              null,
              "SECURITY",
              "APPLICATION_REGISTRATION",
              action);
        try (SecurityCallScope.Scope ignored = SecurityCallScope.open(principal, resource)) {
            return supplier.get();
        }
    }

    @Path("register")
    @PermitAll
    @POST
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response register(@Context UriInfo uirInfo, @NotNull RegistrationRequest registrationRequest) {

        Set<ConstraintViolation<RegistrationRequest>> violations = validator.validate(registrationRequest);

        if (!violations.isEmpty()) {
            RestError error = RestError.builder().build();
            StringWriter writer = new StringWriter();
            violations.forEach(violation -> {
                writer.append(violation.getMessage());
                writer.append("\n");
            });

            error.setStatus(Response.Status.BAD_REQUEST.getStatusCode());
            error.setStatusMessage(writer.toString());
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }

        // check if registration request has already been made?
        Optional<ApplicationRegistration> oRegRequest = withAnonymousRegistrationAccess("view",
                () -> registrationRepo.findByRefName(registrationRequest.getEmail()));
        if (oRegRequest.isPresent()) {
            ApplicationRegistration regRequest = oRegRequest.get();
            RestError error = RestError.builder()
                    .statusMessage("a registration request with the email address: " + regRequest.getUserId() + " is already in the system with the status:" + regRequest.getStatus() + " contact help@b2bintegrator.com for assistance")
                .status(Response.Status.BAD_REQUEST.getStatusCode()).build();
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }

        // create the application registration request
        ApplicationRegistration registration = new ApplicationRegistration();
        registration.setRefName(registrationRequest.getEmail());
        registration.setUserId(registrationRequest.getEmail());

        // Validate the emailAddress
        if (!ValidateUtils.isValidEmailAddress(registrationRequest.getEmail())) {
            RestError error = RestError.builder()
                    .status(Response.Status.BAD_REQUEST.getStatusCode())
            .statusMessage("Email:" + registrationRequest.getEmail() + " is not a valid email address").build();
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }
        registration.setUserEmail(registrationRequest.getEmail());
        // Parse the email to get the company identifier
        String email = registrationRequest.getEmail();
        String secondHalf = email.split("@")[1];
        String identifier = secondHalf.split("\\.")[0];

        Optional<ApplicationRegistration> eregistration = withAnonymousRegistrationAccess("view",
                () -> registrationRepo.findByCompanyIdentifier(identifier));
        if (eregistration.isPresent()) {
            RestError error =RestError.builder()
                    .status(Response.Status.BAD_REQUEST.getStatusCode())
            .statusMessage("Registration request for domain:" + identifier + " has already been made by:" + eregistration.get().getUserEmail() + " and is the state:" + eregistration.get().getStatus()).build();
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }

        registration.setCompanyName(registrationRequest.getCompanyName());
        registration.setCompanyIdentifier(identifier);
        registration.setTerms(registrationRequest.isAcceptedTerms());
        registration.setPassword(registrationRequest.getPassword());
        registration.setFname(registrationRequest.getFname());
        registration.setLname(registrationRequest.getLname());
        registration.setUserTelephone(registrationRequest.getTelephone());

        ApplicationRegistration registrationToSave = registration;
        registration = withAnonymousRegistrationAccess("create", () -> registrationRepo.save(registrationToSave));
        return Response.ok().entity(registration).status(Response.Status.CREATED).build();
    }

    @Path("register")
    @GET
    @PermitAll
    @Produces(MediaType.APPLICATION_JSON)
    public Response register(@QueryParam("refName") String refName) {
        Response response;
        Optional<ApplicationRegistration> opRegRequest = withAnonymousRegistrationAccess("view",
                () -> registrationRepo.findByRefName(refName));

        if (opRegRequest.isPresent()) {
            response = Response.ok(opRegRequest.get()).build();
        } else {
            RestError error = RestError.builder()
                    .status(Response.Status.NOT_FOUND.getStatusCode())
                    .statusMessage("RefName:" + refName + " was not found")
                    .build();

            response = Response.status(Response.Status.NOT_FOUND).entity(error).build();
        }

        return response;
    }


    @Path("me")
    @Authenticated
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response me(@Context SecurityContext securityContext) {
        if (Log.isInfoEnabled())
            Log.info("me: - UserId:" + securityContext.getUserPrincipal().getName());

        try {
            String principalName = securityIdentity.getPrincipal().getName();
            String systemRealm = envConfigUtils.getSystemRealm();
            Optional<CredentialUserIdPassword> credentialOp = findCredential(principalName, null);
            Optional<UserProfile> userProfileOp = userProfileRepo.getBySubject(systemRealm, principalName);
            if (userProfileOp.isEmpty()) {
                userProfileOp = userProfileRepo.getByUserIdWithIgnoreRules(systemRealm, principalName);
            }
            if (userProfileOp.isPresent()) {
                userProfileRepo.fillUIActions(userProfileOp.get());
            }
            else {
                Optional<CredentialUserIdPassword> cred = credentialOp;
                if (cred.isPresent()) {
                    String defaultRealm = cred.get().getDomainContext() != null
                        ? cred.get().getDomainContext().getDefaultRealm()
                        : null;
                    if (defaultRealm != null && !defaultRealm.isBlank() && !systemRealm.equals(defaultRealm)) {
                        Optional<UserProfile> tenantProfile = userProfileRepo.getByUserIdWithIgnoreRules(defaultRealm, cred.get().getUserId());
                        if (tenantProfile.isPresent()) {
                            userProfileRepo.fillUIActions(tenantProfile.get());
                            return Response.ok(withAccessibleRealms(tenantProfile.get(), cred.get(), principalName)).build();
                        }
                    }
                    return Response.ok(withAccessibleRealms(cred.get(), cred.get(), principalName)).build();
                }
            }

            Response response;
            if (userProfileOp.isPresent()) {
                response = Response.ok(withAccessibleRealms(userProfileOp.get(), credentialOp.orElse(null), principalName)).build();
                return response;
            } else {
                RestError error = RestError.builder()
                        .statusMessage("Could not find subject:" + securityContext.getUserPrincipal().getName() + "check userProfile database")
                        .status(Response.Status.NOT_FOUND.getStatusCode())
                        .debugMessage("User could not be found, indicating that the user has not registered in the past")
                        .build();
                return Response.status(Response.Status.NOT_FOUND).entity(error).build();
            }
        } catch (SecurityCheckException e) {
            RestSecurityError error = RestSecurityError.builder()
                    .statusMessage("The user id: %s is not authorized to read the user profile required for login, due to a permission configuration error")
                    .debugMessage(e.getMessage())
                    .status(Response.Status.UNAUTHORIZED.getStatusCode())
                    .securityResponse(e.getResponse())
                    .build();
            return Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
        }
    }


    @POST
    @PermitAll
    @Path("/login")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Successful login", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AuthResponse.class)))
    @APIResponse(responseCode = "401", description = "Unauthorized - Invalid credentials", content = @Content(mediaType = "application/json", schema = @Schema(implementation = RestError.class)))
    public Response login(@Context HttpHeaders headers, AuthRequest authRequest,
                          @QueryParam("provider") @DefaultValue("") String provider) throws IOException, NoSuchAlgorithmException, InvalidKeySpecException {
        Response rc;

        String remoteAddress = headers.getRequestHeaders().getFirst("X-FORWARDED_FOR");
        if (remoteAddress == null) {
            remoteAddress = headers.getRequestHeaders().getFirst("Host");
        }
        String userAgent = headers.getRequestHeaders().getFirst("User-Agent");

        if (Log.isInfoEnabled())
            Log.info("Authentication Attempt:" + authRequest.getUserId() + " Address:" + ((remoteAddress != null) ? remoteAddress : "unknown") + " UserAgent:" + ((userAgent != null) ? userAgent : "unknown"));

        String headerRealm = normalizeLoginRealm(headers.getRequestHeaders().getFirst("X-Realm"));
        String bodyRealm = normalizeLoginRealm(authRequest.getRealm());
        if (headerRealm != null && bodyRealm != null && !headerRealm.equalsIgnoreCase(bodyRealm)) {
            throw new BadRequestException("Conflicting login realms were supplied in the request body and X-Realm header");
        }
        String realm = bodyRealm != null ? bodyRealm : headerRealm;

        Log.infof("Logging in userid: %s realm: %s",authRequest.getUserId(), realm);

        try {
            String providerOverride = (provider == null || provider.isBlank()) ? null : provider;
            AuthLoginService.LoginResult loginResult = authLoginService.login(
                    authRequest.getUserId(), authRequest.getPassword(), providerOverride,
                    authRequest.getApplicationId(), realm);
            if (loginResult.authenticated()) {
                Log.info("Login successful for userId:" + authRequest.getUserId() + " provider:" + loginResult.response().getAuthProvider());
                return Response.ok(loginResult.response()).build();
            }
            if (loginResult.needsApplicationSelection()) {
                Log.infof("Login requires application selection for userId:%s applications:%s",
                        authRequest.getUserId(), loginResult.applications());
                return loginResult.toResponse();
            }
            Log.warn("Login failed for userId:" + authRequest.getUserId() + " providers:" + loginResult.providerFailures());
            // Honors the resolved status (403 for an unauthorized application, else 401).
            return loginResult.toResponse();

        } catch (SecurityException e) {
            RestError error = RestError.builder()
                    .statusMessage(e.getMessage())
                    .status(Response.Status.UNAUTHORIZED.getStatusCode())
                    .build();
            return Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
        }


        //return Response.ok(Map.of(
        //        "accessToken", loginResponse.accessToken(),
        //        "refreshToken", loginResponse.refreshToken()
        //)).build();

        /* Optional<CredentialUserIdPassword> creds = credentialRepo.findByUserId(tenantId,
                authRequest.getUserId(), true);

        if (creds.isPresent() && EncryptionUtils.checkPassword(authRequest.getPassword(), creds.get().getPasswordHash())) {
            // Get the password hash
            AuthResponse response = generateAuthResponse(creds.get().getUserId(),
                    creds.get().getDataDomain().getTenantId(),
                    creds.get().getDefaultRealm(),
                    creds.get().getArea2RealmOverrides(),
                    creds.get().getDataDomain().getOrgRefName(),
                    creds.get().getDataDomain().getAccountNum(),
                    creds.get().getRoles(),
                    tokenDuration,
                    tokenDuration + 3200l,
                    issuer);

            rc = Response.ok(
                    response
            ).build();
        } else {
            if (Log.isInfoEnabled())
                Log.info("Login failed for userId:" + authRequest.getUserId());
            RestError error =RestError.builder().build();
            error.setStatusMessage("Either the user id was not found or the password did not match, check credentials and try again. Are you registered? ");
            error.setStatus(Response.Status.UNAUTHORIZED.getStatusCode());
            error.setReasonMessage("Could not find credential combination");
            rc = Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
        }

        return rc;
         */
    }

    private static String normalizeLoginRealm(String realm) {
        if (realm == null || realm.isBlank()) {
            return null;
        }
        return realm.trim();
    }

    @POST
    @Path("/create-user")
    @FunctionalMapping(area = "SECURITY", domain = "CREDENTIAL_USERID_PASSWORD")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed({ "admin", "system"})
    public Response createUser(CreateUserRequest request,
                               @QueryParam("provider") @DefaultValue("") String provider) {
        com.e2eq.framework.rest.core.DedicatedSecurityInputs.roles(request == null ? null : request.getRoles());
        if (request == null || request.getUserId() == null || request.getUserId().isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(RestError.builder()
                            .status(Response.Status.BAD_REQUEST.getStatusCode())
                            .statusMessage("userId is required")
                            .build())
                    .build();
        }
        UserManagement userManager = provider == null || provider.isBlank()
                ? authProviderFactory.getUserManager()
                : authProviderFactory.getUserManager(provider);
        userManager.createUser(
                request.getUserId(),
                request.getPassword(),
                request.getForceChangePassword(),
                request.getRoles(),
                request.getDomainContext(),
                request.getApplicationRegEx()
        );
        try {
            ensureDirectoryProfile(request);
        }
        catch (RuntimeException e) {
            // A credential without its directory profile is a half-created user (it can sign in and
            // is invisible to the directory). The credential was made by this call, so take it back
            // and report the refusal with nothing left behind.
            removeCredentialCreatedFor(request.getUserId());
            throw e;
        }
        return Response.ok().build();
    }

    private void removeCredentialCreatedFor(String userId) {
        String systemRealm = envConfigUtils.getSystemRealm();
        try {
            java.util.Optional<com.e2eq.framework.model.security.CredentialUserIdPassword> created =
                    credentialRepo.findByUserId(userId, systemRealm, true);
            if (created.isPresent()) {
                credentialRepo.delete(systemRealm, created.get());
            }
        }
        catch (RuntimeException | com.e2eq.framework.exceptions.ReferentialIntegrityViolationException cleanup) {
            Log.errorf(cleanup, "createUser: could not remove the credential of %s after its directory profile was refused", userId);
        }
    }

    /**
     * A credential without a directory profile is a half-created user: it can
     * log in, but it is invisible to the global directory (admin user lists,
     * access assignments) and 404s on {@code /security/me}. Creating a user
     * therefore creates BOTH records in one operation. Idempotent: an existing
     * profile is left untouched. The profile is filed in the same data domain
     * as the credential it describes (the user's domain, which the credential
     * took from the principal that created it), so a tenant's administrators
     * see and manage the users of their tenant and nobody else's.
     */
    private void ensureDirectoryProfile(CreateUserRequest request) {
        String systemRealm = envConfigUtils.getSystemRealm();
        CredentialUserIdPassword credential = credentialRepo
                .findByUserId(request.getUserId(), systemRealm, true)
                .orElseThrow(() -> new IllegalStateException(
                        "Credential missing immediately after create for userId: " + request.getUserId()));

        Optional<UserProfile> existing = userProfileRepo.getBySubject(systemRealm, credential.getSubject());
        if (existing.isEmpty()) {
            existing = userProfileRepo.getByUserIdWithIgnoreRules(systemRealm, request.getUserId());
        }
        if (existing.isPresent()) {
            return;
        }

        UserProfile profile = new UserProfile();
        profile.setUserId(request.getUserId());
        profile.setRefName(request.getUserId());
        profile.setDisplayName(request.getDisplayName() != null && !request.getDisplayName().isBlank()
                ? request.getDisplayName() : request.getUserId());
        profile.setEmail(request.getEmail());
        profile.setFname(request.getFirstName() != null && !request.getFirstName().isBlank()
                ? request.getFirstName() : request.getUserId());
        profile.setLname(request.getLastName() != null && !request.getLastName().isBlank()
                ? request.getLastName() : "user");
        profile.setStatus(UserProfile.Status.ACTIVE);
        profile.setCredentialUserIdPasswordRef(credential.createEntityReference(systemRealm));
        com.e2eq.framework.model.persistent.base.DataDomain userDomain = credential.getDataDomain();
        if (userDomain == null) {
            throw new IllegalStateException("Credential of " + request.getUserId()
                    + " has no data domain; its directory profile cannot be filed");
        }
        profile.setDataDomain(com.e2eq.framework.model.persistent.base.DataDomain.builder()
                .orgRefName(userDomain.getOrgRefName())
                .accountNum(userDomain.getAccountNum())
                .tenantId(userDomain.getTenantId())
                .dataSegment(userDomain.getDataSegment())
                .ownerId(request.getUserId())
                .build());
        userProfileRepo.save(systemRealm, profile);
        Log.infof("createUser: created directory profile for %s in realm %s", request.getUserId(), systemRealm);
    }

    @POST
    @Path("/reset-password")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed({ "admin", "system"})
    public Response resetPassword(ResetPasswordRequest request,
                                  @QueryParam("provider") @DefaultValue("") String provider) {
        try {
            authCredentialService.resetPassword(request, provider);
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(RestError.builder()
                            .status(Response.Status.BAD_REQUEST.getStatusCode())
                            .statusMessage(e.getMessage())
                            .build())
                    .build();
        }
        return Response.ok().build();
    }

    protected AuthResponse generateAuthResponse(@NotNull (message = "subject for generating auth response can not be null") String subject,
                                             @NotNull (message = "the roles array can not be null for generating an auth response") String[] roles,
                                             long durationInSeconds,
                                             long incrementRefreshDuration,
                                             @NotNull(message = "the issuer can not be null for for generating an auth response") String issuer,
                                             CredentialUserIdPassword credential) throws IOException, NoSuchAlgorithmException, InvalidKeySpecException {
        long expiresAt =  TokenUtils.expiresAt(durationInSeconds);
        String userToken = TokenUtils.generateUserToken(
                subject,
                new HashSet<>(Arrays.asList(roles)),
               expiresAt,
                issuer);

        String refreshToken = TokenUtils.generateRefreshToken(
                subject,
                durationInSeconds + incrementRefreshDuration,
                issuer);

        AuthResponse response = new AuthResponse(userToken, refreshToken,expiresAt);
        if (credential != null) {
            String defaultRealm = credential.getDomainContext() != null ? credential.getDomainContext().getDefaultRealm() : null;
            response.setRealm(defaultRealm);
            response.setAccessibleRealms(resolveAccessibleRealms(credential));
        }
        return response;
    }

    @POST
    @Authenticated
    @Path("/refresh")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "Session refreshed",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = AuthResponse.class)))
    @APIResponse(responseCode = "401", description = "Refresh token invalid or no longer authorized",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = RestError.class)))
    public Response refresh(AuthResponse refreshRequest) {
        if (refreshRequest == null || refreshRequest.getRefresh_token() == null
                || refreshRequest.getRefresh_token().isBlank()) {
            RestError error = RestError.builder()
                    .status(Response.Status.BAD_REQUEST.getStatusCode())
                    .statusMessage("refresh_token is required")
                    .build();
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }
        return authLoginService.refresh(refreshRequest.getRefresh_token()).toResponse();
    }

    private Optional<CredentialUserIdPassword> findCredential(String subject, String userId) {
        String systemRealm = envConfigUtils.getSystemRealm();
        if (subject != null && !subject.isBlank()) {
            Optional<CredentialUserIdPassword> bySubject = credentialRepo.findBySubject(subject, systemRealm, true);
            if (bySubject.isPresent()) {
                return bySubject;
            }
        }
        if (userId != null && !userId.isBlank()) {
            Optional<CredentialUserIdPassword> byUserId = credentialRepo.findByUserId(userId, systemRealm, true);
            if (byUserId.isPresent()) {
                return byUserId;
            }
        }
        return Optional.empty();
    }

    private List<AccessibleRealmInfo> resolveAccessibleRealms(CredentialUserIdPassword credential) {
        if (credential == null) {
            return List.of();
        }
        return realmRepo.computeAllowedRealms(credential).stream()
                .map(AccessibleRealmInfo::fromRealm)
                .toList();
    }

    private Map<String, Object> withAccessibleRealms(Object principal, CredentialUserIdPassword credential, String principalName) {
        Map<String, Object> response = objectMapper.convertValue(principal, new TypeReference<Map<String, Object>>() {});
        if (credential != null) {
            if (credential.getUserId() != null && !credential.getUserId().isBlank()) {
                response.putIfAbsent("userId", credential.getUserId());
            }
            if (credential.getSubject() != null && !credential.getSubject().isBlank()) {
                response.putIfAbsent("subject", credential.getSubject());
                response.putIfAbsent("sub", credential.getSubject());
            }
            if (credential.getDomainContext() != null && credential.getDomainContext().getDefaultRealm() != null) {
                response.putIfAbsent("defaultRealm", credential.getDomainContext().getDefaultRealm());
            }
        }
        if (!response.containsKey("sub") && principalName != null && !principalName.isBlank()) {
            response.put("sub", principalName);
        }
        response.put("accessibleRealms", resolveAccessibleRealms(credential));
        return response;
    }

    @POST
    @PermitAll
    @Path("/logout")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response logout() {
        if (Log.isInfoEnabled())
            Log.info("-Logout-");

        com.e2eq.framework.model.securityrules.SecurityContext.clear();
        return Response.ok().build();
    }

    @GET
    @PermitAll
    @Path("healthCheck")
    public Response healthCheck() {
        if (Log.isInfoEnabled())
            Log.info("-HealthCheck-");

        return Response.ok("OK").build();
    }

    @GET
    @Authenticated
    @Path("/authenticated/test")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response test(@Context SecurityContext securityContext) {

        if (Log.isInfoEnabled())
            Log.info("====== TEST CALLED ====");

       /* if (jwt.getClaimNames() != null) {
                for (String claimName: jwt.getClaimNames()) {
                    Log.info(claimName + ":" + jwt.getClaim(claimName));
                }
        } */

        if (securityContext.getUserPrincipal() == null) {
            RestError error = RestError.builder().build();
            error.setStatusMessage("The security Principal is null");
            error.setStatus(Response.Status.UNAUTHORIZED.getStatusCode());
            return Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
        }

        Log.info("Security Context:");
        Log.info("   Principal Name:" + securityContext.getUserPrincipal().getName());
        Log.info("   IsSecure:" + securityContext.isSecure());
        Log.info("   Authentication Scheme:" + securityContext.getAuthenticationScheme());
        Log.info("   Is User Role:" + securityContext.isUserInRole(Role.user.toString()));
        Log.info("   Is Admin Role:" + securityContext.isUserInRole(Role.admin.toString()));

        Log.info("--- Security Identity ---");
        Log.info("  Is Anonymous:" + securityIdentity.isAnonymous());
        for (String r : securityIdentity.getRoles()) {
            Log.info("  Role:" + r);
        }
        Log.info("  Is Authenticated:" + securityIdentity.getRoles());
        Log.info("  Principal:" + securityIdentity.getPrincipal().getName());

        Log.info("=== Principal Context ---");
        Log.info("Context is present:" + com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().isPresent());
        if (com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().isPresent()) {
            Log.info("Context:" + com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().get().toString());
        }

        Date date = new Date();
        if (jwt != null) {
            Log.info("JWT:");
            Log.info("  Issuer:" + jwt.getIssuer());
            Log.info("  Subject:" + jwt.getSubject());
            Log.info("  Issued At:" + jwt.getIssuedAtTime());
            Log.info("  Expires At:" + jwt.getExpirationTime());
            long epochSeconds = System.currentTimeMillis() / 1000L;

            // Convert seconds since epoch to LocalDateTime
            LocalDateTime localDate = LocalDateTime.ofInstant(Instant.ofEpochSecond(jwt.getExpirationTime()), ZoneId.systemDefault());

            Log.info("Token will expire at: " + localDate);
            // convert localDate to date
            date = Date.from(localDate.atZone(ZoneId.systemDefault()).toInstant());

        }

        return Response.ok("Principle:" +
                securityContext.getUserPrincipal().getName()
                + " is authenticated/n" + "Token will expire at: " + date).build();
    }


    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/enableRealmOverride")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response enableRealmOverride( @QueryParam("subject") String subject, @QueryParam("realmRegEx") String realmRegEx) {
        authProviderFactory.getUserManager().enableRealmOverrideWithSubject(subject,  realmRegEx);
        return Response.ok().build();
    }

    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/disableRealmOverride")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response disableRealmOverride( @QueryParam("subject") String subject) {
        authProviderFactory.getUserManager().disableRealmOverrideWithSubject(subject);
        return Response.ok().build();
    }

    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/enableApplicationOverride")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response enableApplicationOverride(@QueryParam("subject") String subject,
                                              @QueryParam("applicationRegEx") String applicationRegEx) {
        try {
            return Response.ok(credentialRepo.saveApplicationRegExBySubject(subject, applicationRegEx)).build();
        } catch (IllegalArgumentException invalidPattern) {
            throw new BadRequestException(invalidPattern.getMessage());
        }
    }

    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/disableApplicationOverride")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response disableApplicationOverride(@QueryParam("subject") String subject) {
        return Response.ok(credentialRepo.saveApplicationRegExBySubject(subject, null)).build();
    }

    /** Lets the credential {@code request.subject} impersonate, as its impersonation script allows. */
    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/enableImpersonation")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response enableImpersonation(EnableImpersonationRequest request) {
        authProviderFactory.getUserManager().enableImpersonationWithSubject(request.getSubject(), request.getImpersonationScript(), request.getRealmRegExFilter(), request.getRealmToEnableIn());
        return Response.ok().build();
    }

    @PUT
    @RolesAllowed({"admin", "system"})
    @Path("/disableImpersonation/withSubject/{subject}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response disableImpersonation(@PathParam("subject") String subject) {
        authProviderFactory.getUserManager().disableImpersonationWithSubject(subject);
        return Response.ok().build();
    }

}
