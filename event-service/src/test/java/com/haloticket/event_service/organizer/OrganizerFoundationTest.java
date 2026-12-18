package com.haloticket.event_service.organizer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.dto.EventCreateRequest;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.service.EventCatalogWriter;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.repository.OrganizerModerationRepository;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import com.haloticket.event_service.shared.config.JwtRoleConverter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

import com.haloticket.event_service.shared.client.NotificationAdminDirectoryClient;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.shared.authz.EventPermissions;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm thử Phase 1 — Organizer Foundation trên H2 (MODE=PostgreSQL):
 * quản lý nhiều Ban tổ chức, phân quyền độc lập cấp BTC vs cấp sự kiện,
 * thu hồi thành viên, chống xung đột lợi ích và gắn khóa BTC chính khi tạo/sửa sự kiện.
 */
@org.springframework.test.context.ActiveProfiles("h2test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:orgfoundation;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "blog.seed-default-categories=false",
        "blog.cache.enabled=false",
        "interaction.mongo.initialize=false",
        "blog.notification.outbox-poll-ms=600000",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class OrganizerFoundationTest {

    private final ObjectMapper json = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired JwtRoleConverter converter;
    @Autowired CallerIds callerIds;
    @Autowired EventOrganizerRepository organizers;
    @Autowired OrganizerMemberRepository organizerMembers;
    @Autowired OrganizerModerationRepository organizerModeration;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired OrganizerAccessService organizerAccessService;
    @Autowired EventCatalogWriter catalogWriter;
    @Autowired EventPermissions permissions;
    @Autowired BlogNotificationOutboxRepository outbox;
    @Autowired BlogPostRepository blogPosts;
    @Autowired BlogRevisionRepository blogRevisions;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean NotificationAdminDirectoryClient recipientDirectory;

    @BeforeEach
    void setUp() {
        outbox.deleteAll();
        blogRevisions.deleteAll();
        blogPosts.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizerMembers.deleteAll();
        organizerModeration.deleteAll();
        organizers.deleteAll();
        callerIds.clear();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String token = call.getArgument(0, String.class);
            String raw = token.replaceFirst("^Bearer\\s+", "");
            String userId = "u-" + raw.replaceFirst("^kc-", "");
            boolean eligible = !raw.contains("unverified");
            return new OrganizerEligibilityResponse(eligible, userId, null, eligible ? null : "EKYC_NOT_STARTED");
        });

        when(userInternalClient.getUserById(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0, String.class);
            return InternalUserResponse.builder()
                    .id(id)
                    .fullName("User " + id)
                    .email(id + "@example.com")
                    .status("ACTIVE")
                    .build();
        });
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String who) {
        if (who == null) return request;
        List<String> roles = who.startsWith("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
        Jwt jwt = Jwt.withTokenValue("kc-" + who).header("alg", "none").subject("kc-" + who).claim("roles", roles).build();
        return request.with(authentication(converter.convert(jwt))).header("Authorization", "kc-" + who);
    }

    private JsonNode performJson(MockHttpServletRequestBuilder req, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(req).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    @Test
    void platformAdminSuspendsOnlyOneOrganizerAndRestoresWithoutReopeningSales() throws Exception {
        String owner = "same-owner";
        String target = seedOrganizer(owner, "Target Team").get("id").asText();
        String other = seedOrganizer(owner, "Other Team").get("id").asText();
        var organizer = organizers.findById(target).orElseThrow();
        var activeEvent = events.saveAndFlush(Event.builder().title("Active Event").createdBy("u-" + owner)
                .primaryOrganizerId(target).organizers(List.of(organizer)).eventStatus(EventStatus.APPROVED)
                .eventApprovalStatus(EventApprovalStatus.APPROVED).startTime(LocalDateTime.now().plusDays(1))
                .endTime(LocalDateTime.now().plusDays(2)).saleStartTime(LocalDateTime.now().minusHours(2))
                .saleEndTime(LocalDateTime.now().plusHours(4)).build());
        var waiting = events.saveAndFlush(Event.builder().title("Waiting Event").createdBy("u-" + owner)
                .primaryOrganizerId(target).organizers(List.of(organizer)).eventStatus(EventStatus.PENDING)
                .eventApprovalStatus(EventApprovalStatus.PENDING).build());
        String endpoint = "/api/events/admin/organizers/" + target;
        mvc.perform(as(get("/api/events/admin/organizers"), owner)).andExpect(status().isForbidden());
        mvc.perform(as(get("/api/events/admin/organizers"), "admin-operator"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        mvc.perform(as(get(endpoint), "admin-operator")).andExpect(status().isOk())
                .andExpect(jsonPath("$.organizer.owner.email").value("u-" + owner + "@example.com"))
                .andExpect(jsonPath("$.organizer.eventCount").value(2))
                .andExpect(jsonPath("$.impact.onSale").value(1))
                .andExpect(jsonPath("$.impact.pending").value(1));

        mvc.perform(as(post(endpoint + "/suspend"), "admin-operator").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"review\",\"acknowledged\":false}")).andExpect(status().isBadRequest());
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(as(post(endpoint + "/suspend"), "admin-operator").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reason\":\"review\",\"acknowledged\":true}")).andExpect(status().isOk());
        }
        assertThat(organizerModeration.findByOrganizerIdOrderByCreatedAtDescIdDesc(target)).hasSize(1);
        assertThat(organizers.findById(other).orElseThrow().getStatus()).isEqualTo(EventOrganizerStatus.ACTIVE);
        assertThat(organizerAccessService.forUser("u-" + owner, target, false).permissions())
                .contains(OrganizerPermission.ORGANIZER_READ).doesNotContain(OrganizerPermission.ORGANIZER_EVENT_CREATE,
                        OrganizerPermission.ORGANIZER_MEMBER_MANAGE, OrganizerPermission.BLOG_MANAGE);
        assertThat(organizerAccessService.forUser("u-" + owner, other, false).permissions())
                .contains(OrganizerPermission.ORGANIZER_EVENT_CREATE);
        assertThat(permissions.forUser("u-" + owner, activeEvent.getId(), false).permissions())
                .contains(Permission.CHECKIN_SCAN, Permission.FINANCE)
                .doesNotContain(Permission.EVENT_EDIT, Permission.BLOG_MANAGE, Permission.MEMBERS_MANAGE);
        mvc.perform(as(patch("/api/events/" + waiting.getId() + "/approve"), "admin-operator"))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/events/" + activeEvent.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.organizerSalesPaused").value(true));

        mvc.perform(as(post(endpoint + "/restore"), "admin-operator").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"review finished\"}")).andExpect(status().isOk());
        mvc.perform(get("/api/events/" + activeEvent.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.organizerSuspended").value(false))
                .andExpect(jsonPath("$.organizerSalesPaused").value(true));
        mvc.perform(as(post("/api/events/" + activeEvent.getId() + "/sales/resume"), "outsider"))
                .andExpect(status().isForbidden());
        mvc.perform(as(post("/api/events/" + activeEvent.getId() + "/sales/resume"), "admin-operator"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/events/" + activeEvent.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.organizerSalesPaused").value(false));
        mvc.perform(as(get(endpoint), "admin-operator")).andExpect(status().isOk())
                .andExpect(jsonPath("$.history[0].action").value("RESTORED"))
                .andExpect(jsonPath("$.history[1].action").value("SUSPENDED"));
    }

    @Test
    void singleUserCanOwnMultipleOrganizersWithDistinctIdsAndUniqueSlugs() throws Exception {
        JsonNode org1 = seedOrganizer("org-owner", "GenZania Entertainment");

        JsonNode org2 = seedOrganizer("org-owner", "GenZania Entertainment");

        assertThat(org1.get("id").asText()).isNotBlank();
        assertThat(org2.get("id").asText()).isNotBlank();
        assertThat(org2.get("id").asText()).isNotEqualTo(org1.get("id").asText());
        assertThat(org1.get("slug").asText()).isEqualTo("genzania-entertainment");
        assertThat(org2.get("slug").asText()).isEqualTo("genzania-entertainment-2");
        assertThat(org1.get("role").asText()).isEqualTo("OWNER");

        JsonNode myOrgs = performJson(as(get("/api/organizer/organizations"), "org-owner"), 200);
        assertThat(myOrgs.size()).isEqualTo(2);
    }

    @Test
    void organizationProfileAndMembersEnforceOrganizerPermissions() throws Exception {
        JsonNode org = seedOrganizer("owner1", "Halo Music");
        String orgId = org.get("id").asText();

        // Add STAFF (only ORGANIZER_READ) and MANAGER (cannot ORGANIZER_UPDATE or ORGANIZER_MEMBER_MANAGE)
        JsonNode staffMember = seedMember(orgId, "u-staff1", OrganizerMemberRole.STAFF);
        String staffMemberId = staffMember.get("id").asText();

        seedMember(orgId, "u-manager1", OrganizerMemberRole.MANAGER);

        // STAFF can read their organization profile without access to the member directory
        mvc.perform(as(get("/api/organizer/organizations/" + orgId), "staff1")).andExpect(status().isOk());
        mvc.perform(as(get("/api/organizer/organizations/" + orgId + "/members"), "staff1")).andExpect(status().isForbidden());
        mvc.perform(as(patch("/api/organizer/organizations/" + orgId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "Hacked Name"))), "staff1"))
                .andExpect(status().isForbidden());
        mvc.perform(as(post("/api/organizer/organizations/" + orgId + "/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("userId", "u-outsider", "role", "STAFF"))), "manager1"))
                .andExpect(status().isForbidden());

        // Outsider cannot read
        mvc.perform(as(get("/api/organizer/organizations/" + orgId), "outsider")).andExpect(status().isForbidden());

        // Owner can update org and change member role
        JsonNode updated = performJson(as(patch("/api/organizer/organizations/" + orgId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("contactInformation", "contact@halo.vn"))), "owner1"), 200);
        assertThat(updated.get("name").asText()).isEqualTo("Halo Music");
        assertThat(updated.get("contactInformation").asText()).isEqualTo("contact@halo.vn");

        JsonNode promoted = performJson(as(patch("/api/organizer/organizations/" + orgId + "/members/" + staffMemberId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("role", "ADMIN"))), "owner1"), 200);
        assertThat(promoted.get("role").asText()).isEqualTo("ADMIN");

        // Now promoted ADMIN can update org
        mvc.perform(as(patch("/api/organizer/organizations/" + orgId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("description", "Updated by admin"))), "staff1"))
                .andExpect(status().isOk());
    }

    @Test
    void eventMemberOnEventACannotAccessOrganizerOrEventB() throws Exception {
        JsonNode org = seedOrganizer("owner1", "Sao Mai Group");
        String orgId = org.get("id").asText();

        Event eventA = events.save(Event.builder()
                .title("Event A")
                .primaryOrganizerId(orgId)
                .createdBy("u-owner1")
                .eventStatus(EventStatus.LIVE)
                .build());
        Event eventB = events.save(Event.builder()
                .title("Event B")
                .primaryOrganizerId(orgId)
                .createdBy("u-owner1")
                .eventStatus(EventStatus.LIVE)
                .build());

        // Assign user as ADMIN strictly on Event A (NOT an OrganizerMember of Sao Mai Group)
        assignments.save(StaffAssignment.builder()
                .event(eventA)
                .userId("u-event-only")
                .role(StaffRole.ADMIN)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());

        assertThat(organizerAccessService.activeOrganizerIdsForUser("u-event-only")).isEmpty();
        assertThat(organizerAccessService.forUser("u-event-only", orgId, false).has(OrganizerPermission.ORGANIZER_READ)).isFalse();
        mvc.perform(as(get("/api/organizer/organizations/" + orgId), "event-only")).andExpect(status().isForbidden());

        Set<String> accessible = organizerAccessService.accessibleEventIdsForInteraction(
                "u-event-only", Permission.REVIEW_READ, OrganizerPermission.REVIEW_READ);
        assertThat(accessible).containsExactly(eventA.getId());
        assertThat(accessible).doesNotContain(eventB.getId());
        assertThat(organizerAccessService.canAccessEventInteraction(
                "u-event-only", eventA, Permission.REVIEW_READ, OrganizerPermission.REVIEW_READ, false)).isTrue();
        assertThat(organizerAccessService.canAccessEventInteraction(
                "u-event-only", eventB, Permission.REVIEW_READ, OrganizerPermission.REVIEW_READ, false)).isFalse();
    }

    @Test
    void revokingMemberRemovesAccessImmediatelyButPreservesConflictOfInterestHistory() throws Exception {
        JsonNode org = seedOrganizer("ownerA", "Org Alpha");
        String orgId = org.get("id").asText();

        JsonNode added = seedMember(orgId, "u-former", OrganizerMemberRole.MANAGER);
        String memberId = added.get("id").asText();

        Event eventA = events.save(Event.builder()
                .title("Alpha Fest")
                .primaryOrganizerId(orgId)
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .build());

        assertThat(organizerAccessService.forUser("u-former", orgId, false).has(OrganizerPermission.REVIEW_REPLY)).isTrue();

        // Revoke membership
        mvc.perform(as(delete("/api/organizer/organizations/" + orgId + "/members/" + memberId), "ownerA"))
                .andExpect(status().isNoContent());

        // Access is immediately gone
        assertThat(organizerAccessService.activeOrganizerIdsForUser("u-former")).isEmpty();
        assertThat(organizerAccessService.forUser("u-former", orgId, false).inactive()).isTrue();
        assertThat(organizerAccessService.forUser("u-former", orgId, false).has(OrganizerPermission.ORGANIZER_READ)).isFalse();
        mvc.perform(as(get("/api/organizer/organizations/" + orgId), "former")).andExpect(status().isForbidden());

        // Conflict of interest MUST STILL BE TRUE so former member cannot self-review
        assertThat(organizerAccessService.hasConflictOfInterest("u-former", eventA)).isTrue();
    }

    @Test
    void organizerOfUnrelatedOrgHasNoConflictOfInterestOnOtherOrgEvent() throws Exception {
        JsonNode orgA = seedOrganizer("ownerA", "Org A");
        seedOrganizer("ownerB", "Org B");

        Event eventA = events.save(Event.builder()
                .title("Concert A")
                .primaryOrganizerId(orgA.get("id").asText())
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .build());

        assertThat(organizerAccessService.hasConflictOfInterest("u-ownerB", eventA)).isFalse();
        assertThat(organizerAccessService.hasConflictOfInterest("u-ownerA", eventA)).isTrue();
    }

    @Test
    void cannotDemoteOrRevokeLastActiveOwner() throws Exception {
        JsonNode org = seedOrganizer("owner1", "Sole Owner Org");
        String orgId = org.get("id").asText();

        JsonNode members = performJson(as(get("/api/organizer/organizations/" + orgId + "/members"), "owner1"), 200);
        String ownerMemberId = members.get(0).get("id").asText();

        mvc.perform(as(patch("/api/organizer/organizations/" + orgId + "/members/" + ownerMemberId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("role", "ADMIN"))), "owner1"))
                .andExpect(status().isConflict());

        mvc.perform(as(delete("/api/organizer/organizations/" + orgId + "/members/" + ownerMemberId), "owner1"))
                .andExpect(status().isConflict());
    }

    @Test
    void eventCreationWithExplicitOrganizerIdValidatesMembershipAndPreservesCreatedBy() throws Exception {
        JsonNode org = seedOrganizer("owner1", "Event Host Org");
        String orgId = org.get("id").asText();

        seedMember(orgId, "u-co-admin", OrganizerMemberRole.ADMIN);

        // Outsider fails 403
        EventCreateRequest outsiderReq = baseEventRequest("Outsider Event");
        outsiderReq.setOrganizerId(orgId);
        assertThatThrownBy(() -> catalogWriter.save(outsiderReq, "u-outsider"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("ORGANIZER_ACCESS_DENIED");

        // Authorized ADMIN creates event under Org -> sets primaryOrganizerId & createdBy
        EventCreateRequest adminReq = baseEventRequest("Co-Admin Event");
        adminReq.setOrganizerId(orgId);
        EventCatalogWriter.Saved created = catalogWriter.save(adminReq, "u-co-admin");
        assertThat(created.event().getPrimaryOrganizerId()).isEqualTo(orgId);
        assertThat(created.event().getCreatedBy()).isEqualTo("u-co-admin");

        // Another event-authorized editor (e.g. u-owner1 added as event ADMIN) updates event -> createdBy must remain u-co-admin
        assignments.save(StaffAssignment.builder()
                .event(created.event())
                .userId("u-owner1")
                .role(StaffRole.ADMIN)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());
        EventCreateRequest editReq = baseEventRequest("Co-Admin Event Updated");
        editReq.setEventId(created.event().getId());
        editReq.setOrganizerId(orgId);
        EventCatalogWriter.Saved updated = catalogWriter.save(editReq, "u-owner1");
        assertThat(updated.event().getPrimaryOrganizerId()).isEqualTo(orgId);
        assertThat(updated.event().getCreatedBy()).isEqualTo("u-co-admin");
    }

    @Test
    void autosaveAndSubmissionKeepOrganizerInformationOnTheEvent() {
        long profilesBefore = organizers.count();
        long membershipsBefore = organizerMembers.count();
        EventCreateRequest draft = baseEventRequest("First event");
        draft.setOrganizerName(null);
        draft.setOrganizerInfo(null);
        Event saved = catalogWriter.save(draft, "u-new-organizer").event();
        assertThat(saved.getPrimaryOrganizerId()).isNull();

        draft.setEventId(saved.getId());
        draft.setOrganizerName("New Lantern Music");
        draft.setOrganizerInfo("Live music production");
        catalogWriter.save(draft, "u-new-organizer");
        draft.setStatus("PENDING");
        catalogWriter.save(draft, "u-new-organizer");
        assertThat(organizers.count()).isEqualTo(profilesBefore);
        assertThat(organizerMembers.count()).isEqualTo(membershipsBefore);
    }

    @Test
    void approvalReusesOwnerProfileAndReturnsSpecificConflictForAnotherApplicant() throws Exception {
        String orgId = seedOrganizer("owner1", "Lantern Studio").path("id").asText();
        for (String applicant : List.of("u-outsider", "u-owner1")) {
            Event pending = events.save(Event.builder().title("Private show").createdBy(applicant)
                    .isPrivate(true).eventStatus(EventStatus.PENDING).eventApprovalStatus(EventApprovalStatus.PENDING)
                    .registerNewOrganizer(true).draftOrganizerName("LANTERN studio")
                    .draftOrganizerInfo("Do not replace profile").draftPayoutSynced(true).build());
            var result = mvc.perform(as(patch("/api/events/" + pending.getId() + "/approve"), "admin-1"));
            if (applicant.equals("u-outsider")) {
                result.andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("ORGANIZER_NAME_ALREADY_EXISTS"));
                assertThat(events.findById(pending.getId()).orElseThrow().getEventApprovalStatus())
                        .isEqualTo(EventApprovalStatus.PENDING);
            } else {
                result.andExpect(status().isOk());
                Event approved = events.findById(pending.getId()).orElseThrow();
                assertThat(approved.getPrimaryOrganizerId()).isEqualTo(orgId);
                assertThat(approved.getIsPrivate()).isTrue();
                mvc.perform(get("/api/events/" + pending.getId())).andExpect(status().isOk());
            }
        }
        assertThat(organizers.count()).isOne();
        assertThat(organizerMembers.count()).isOne();
        assertThat(outbox.findAll()).extracting(row -> row.getEventType()).containsExactly("EVENT_APPROVED");
    }

    @Test
    void approvalAloneCreatesOrganizerAndEnqueuesRoleAndNotificationExactlyOnce() throws Exception {
        mvc.perform(as(post("/api/organizer/organizations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Legacy bypass\"}"), "applicant"))
                .andExpect(status().isMethodNotAllowed());

        EventCreateRequest req = baseEventRequest("First Approval");
        req.setClientDraftKey("00000000-0000-4000-8000-000000000011");
        req.setOrganizerName("Lantern Studio");
        req.setOrganizerInfo("Event production");
        req.setAccountHolder("Applicant");
        req.setAccountNumber("12345678");
        Event draft = catalogWriter.save(req, "u-applicant").event();
        assertThat(catalogWriter.save(req, "u-applicant").event().getId()).isEqualTo(draft.getId());
        assertThat(outbox.count()).isZero();
        mvc.perform(as(patch("/api/events/" + draft.getId() + "/approve"), "admin-1"))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/events/" + draft.getId())).andExpect(status().isNotFound());
        mvc.perform(as(get("/api/events/" + draft.getId()), "applicant")).andExpect(status().isOk())
                .andExpect(jsonPath("$.clientDraftKey").value(req.getClientDraftKey()));
        mvc.perform(as(get("/api/events/my-events"), "applicant")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].clientDraftKey").value(req.getClientDraftKey()));
        mvc.perform(as(get("/api/events/my-events"), "outsider")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        assertThat(permissions.forUser("u-applicant", draft.getId(), false).permissions()).containsExactly(Permission.EVENT_EDIT);

        req.setEventId(draft.getId());
        req.setStatus("PENDING");
        catalogWriter.save(req, "u-applicant");
        assertThat(organizers.count()).isZero();
        assertThat(organizerMembers.count()).isZero();
        mvc.perform(as(patch("/api/events/" + draft.getId() + "/approve"), "applicant"))
                .andExpect(status().isForbidden());
        String approvalPath = "/api/events/" + draft.getId() + "/approve";
        mvc.perform(as(patch(approvalPath), "admin-1")).andExpect(status().isConflict());
        Event unsynced = events.findById(draft.getId()).orElseThrow();
        assertThat(unsynced.getDraftPayoutData()).isNotBlank();
        assertThat(unsynced.getDraftPayoutSynced()).isFalse();
        catalogWriter.markDraftPayoutSynced(draft.getId(), unsynced.getDraftPayoutData());
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<String> approve = () -> {
                start.await();
                return performJson(as(patch(approvalPath), "admin-1"), 200).path("primaryOrganizerId").asText();
            };
            var first = executor.submit(approve);
            var second = executor.submit(approve);
            start.countDown();
            assertThat(first.get()).isNotBlank().isEqualTo(second.get());
        }
        assertThat(organizers.count()).isEqualTo(1);
        assertThat(organizerMembers.count()).isEqualTo(1);
        assertThat(assignments.findByEventId(draft.getId())).isEmpty();
        assertThat(permissions.forUser("u-applicant", draft.getId(), false).has(Permission.FINANCE)).isTrue();
        assertThat(outbox.findAll().stream().map(row -> row.getEventType()).toList())
                .containsExactlyInAnyOrder("NEW_EVENT_APPROVAL", "ORGANIZER_APPLICATION_SUBMITTED", "ORGANIZER_ROLE_GRANT", "EVENT_APPROVED");
    }

    @Test
    void rejectingAnUpdatePreservesPublicationAndTheOriginalOrganizer() throws Exception {
        String orgId = seedOrganizer("owner1", "Original organizer").path("id").asText();
        Event published = events.save(Event.builder().title("Published event").primaryOrganizerId(orgId)
                .createdBy("u-owner1").eventStatus(EventStatus.LIVE)
                .eventApprovalStatus(EventApprovalStatus.UPDATE_PENDING).build());
        mvc.perform(as(patch("/api/events/" + published.getId() + "/reject")
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Please review changes\"}"), "admin-1"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/events/" + published.getId())).andExpect(status().isOk());
        EventCreateRequest request = baseEventRequest("Application under a different brand");
        request.setStatus("PENDING");
        request.setEventId(published.getId());
        request.setRegisterNewOrganizer(true);
        assertThatThrownBy(() -> catalogWriter.save(request, "u-owner1"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("EVENT_ORGANIZER_CHANGE_NOT_ALLOWED");
    }

    @Test
    void revokedApplicantCannotWithdrawAnExistingOrganizationsPendingEvent() throws Exception {
        String orgId = seedOrganizer("owner1", "Organization under review").path("id").asText();
        seedMember(orgId, "u-former", OrganizerMemberRole.ADMIN);
        Event pending = events.save(Event.builder().title("Pending event").primaryOrganizerId(orgId)
                .createdBy("u-former").eventStatus(EventStatus.PENDING)
                .eventApprovalStatus(EventApprovalStatus.PENDING).build());
        OrganizerMember former = organizerMembers.findByOrganizerIdAndUserId(orgId, "u-former").orElseThrow();
        former.setMembershipStatus(OrganizerMembershipStatus.REVOKED);
        organizerMembers.save(former);
        String path = "/api/events/" + pending.getId() + "/cancel-approval-request";
        mvc.perform(as(patch(path), "former")).andExpect(status().isForbidden());
        mvc.perform(as(patch(path), "owner1")).andExpect(status().isOk());
    }

    @Test
    void invitationRequiresConsentAndRevocationIsScopedToOrganizationAssignment() throws Exception {
        String org = seedOrganizer("owner1", "Organization A").path("id").asText();
        String otherOrg = seedOrganizer("owner2", "Organization B").path("id").asText();
        seedMember(otherOrg, "u-invitee", OrganizerMemberRole.STAFF);
        when(recipientDirectory.resolve("invitee@example.com")).thenReturn(new NotificationAdminDirectoryClient.Account("u-invitee"));
        JsonNode invited = performJson(as(post("/api/organizer/organizations/" + org + "/members")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                    "email", "invitee@example.com", "role", "STAFF"))), "owner1"), 201);
        String invitePath = "/api/organizer/organizations/" + org + "/invitations/" + invited.path("id").asText();
        assertThat(invited.path("status").asText()).isEqualTo("PENDING");
        assertThat(performJson(as(get("/api/organizer/organizations/" + org + "/members"), "owner1"), 200).size()).isEqualTo(1);
        mvc.perform(as(post(invitePath + "/respond").param("accept", "true"), "outsider")).andExpect(status().isNotFound());
        mvc.perform(as(post(invitePath + "/respond").param("accept", "true"), "invitee")).andExpect(status().isOk());
        mvc.perform(as(post(invitePath + "/respond").param("accept", "true"), "invitee")).andExpect(status().isOk());

        String membership = organizerMembers.findByOrganizerIdAndUserId(org, "u-invitee").orElseThrow().getId();
        Event inside = events.save(Event.builder().title("Assigned").primaryOrganizerId(org).eventStatus(EventStatus.LIVE).build());
        Event outside = events.save(Event.builder().title("Other").primaryOrganizerId(otherOrg).eventStatus(EventStatus.LIVE).build());
        String assignmentPath = "/api/organizer/organizations/" + org + "/members/" + membership + "/assignments/";
        mvc.perform(as(put(assignmentPath + outside.getId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"CHECKIN_STAFF\"}"), "owner1")).andExpect(status().isNotFound());
        mvc.perform(as(put(assignmentPath + inside.getId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"CHECKIN_STAFF\"}"), "owner1")).andExpect(status().isNoContent());
        assertThat(permissions.forUser("u-invitee", inside.getId(), false).has(Permission.CHECKIN_SCAN)).isTrue();
        assertThat(permissions.forUser("u-invitee", inside.getId(), false).has(Permission.FINANCE)).isFalse();
        mvc.perform(as(delete("/api/organizer/organizations/" + org + "/members/" + membership), "owner1"))
                .andExpect(status().isNoContent());
        assertThat(permissions.forUser("u-invitee", inside.getId(), false).permissions()).isEmpty();
        assertThat(organizerAccessService.activeOrganizerIdsForUser("u-invitee")).containsExactly(otherOrg);
        assertThat(outbox.findAll().stream().filter(row -> "ORGANIZER_ROLE_GRANT".equals(row.getEventType())).count()).isEqualTo(1);
    }

    @Test
    void resendingAnExpiredInvitationInvalidatesItsOldLink() throws Exception {
        String org = seedOrganizer("owner1", "Organization with invitations").path("id").asText();
        when(recipientDirectory.resolve("invitee@example.com"))
                .thenReturn(new NotificationAdminDirectoryClient.Account("u-invitee"));
        String invitations = "/api/organizer/organizations/" + org + "/invitations/";
        JsonNode invited = performJson(as(post("/api/organizer/organizations/" + org + "/members")
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"invitee@example.com\",\"role\":\"STAFF\"}"),
                "owner1"), 201);
        String previous = invitations + invited.path("id").asText();
        OrganizerMember row = organizerMembers.findByOrganizerIdAndUserId(org, "u-invitee").orElseThrow();
        row.setInvitationExpiresAt(LocalDateTime.now().minusMinutes(1));
        organizerMembers.save(row);
        mvc.perform(as(post(previous + "/respond").param("accept", "true"), "invitee"))
                .andExpect(status().isConflict());
        JsonNode resent = performJson(as(post(previous + "/manage").param("resend", "true"), "owner1"), 200);
        assertThat(resent.path("id").asText()).isNotEqualTo(invited.path("id").asText());
        mvc.perform(as(post(previous + "/respond").param("accept", "true"), "invitee"))
                .andExpect(status().isNotFound());
        String current = invitations + resent.path("id").asText();
        mvc.perform(as(post(current + "/manage").param("resend", "false"), "owner1")).andExpect(status().isOk());
        mvc.perform(as(post(current + "/respond").param("accept", "true"), "invitee")).andExpect(status().isConflict());
    }

    @Test
    void publicProfileWorksWithoutAuthBySlugOrIdAndHidesRevokedOrganizers() throws Exception {
        EventOrganizer activeOrg = organizers.save(EventOrganizer.builder()
                .userId("u-pub")
                .name("Public Org")
                .slug("public-org")
                .description("Best concerts")
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        EventOrganizer revokedOrg = organizers.save(EventOrganizer.builder()
                .userId("u-rev")
                .name("Revoked Org")
                .slug("revoked-org")
                .status(EventOrganizerStatus.REVOKED)
                .build());

        events.save(Event.builder()
                .title("Upcoming Public Show")
                .primaryOrganizerId(activeOrg.getId())
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().plusDays(10))
                .endTime(LocalDateTime.now().plusDays(10).plusHours(3))
                .build());
        for (boolean privateEvent : List.of(false, true)) {
            events.save(Event.builder()
                    .title(privateEvent ? "Private Finished Show" : "Public Finished Show")
                    .primaryOrganizerId(activeOrg.getId())
                    .eventStatus(EventStatus.COMPLETED)
                    .isPrivate(privateEvent)
                    .startTime(LocalDateTime.now().minusDays(2))
                    .endTime(LocalDateTime.now().minusDays(2).plusHours(3))
                    .build());
        }

        mvc.perform(get("/api/organizers/public-org/profile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(activeOrg.getId()))
                .andExpect(jsonPath("$.slug").value("public-org"))
                .andExpect(jsonPath("$.totalEvents").value(2))
                .andExpect(jsonPath("$.upcomingEvents").value(1))
                .andExpect(jsonPath("$.pastEvents").value(1));

        mvc.perform(get("/api/organizers/" + activeOrg.getId() + "/profile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Public Org"));

        mvc.perform(get("/api/organizers/" + activeOrg.getSlug() + "/events").param("scope", "upcoming"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].title").value("Upcoming Public Show"));

        mvc.perform(get("/api/organizers/public-org/events").param("scope", "past"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].title").value("Public Finished Show"));

        mvc.perform(get("/api/organizers/" + revokedOrg.getSlug() + "/profile"))
                .andExpect(status().isNotFound());
    }

    @Test
    void userWithTwoActiveOrganizersCanSaveSeparateRegistrationAsDraft() throws Exception {
        seedOrganizer("owner1", "First Org");
        seedOrganizer("owner1", "Second Org");

        EventCreateRequest reqWithoutOrgId = baseEventRequest("Ambiguous Org Event");
        assertThat(catalogWriter.save(reqWithoutOrgId, "u-owner1").event().getPrimaryOrganizerId()).isNull();
    }

    @Test
    void revokedOrganizerMemberCannotUpdateOrgProfileOrCreateEventsEvenWhenProfileUserIdMatches() {
        EventOrganizer org = organizers.save(EventOrganizer.builder()
                .userId("u-rev-owner")
                .name("Original Org Name")
                .slug("original-org-name")
                .description("Original Description")
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(org.getId())
                .userId("u-rev-owner")
                .role(OrganizerMemberRole.OWNER)
                .membershipStatus(OrganizerMembershipStatus.REVOKED)
                .build());

        // Existing revoked membership does not prevent a separate application draft
        EventCreateRequest createNoOrg = baseEventRequest("Blocked Create");
        assertThat(catalogWriter.save(createNoOrg, "u-rev-owner").event().getPrimaryOrganizerId()).isNull();

        // Creating a new event with explicit organizerId must fail
        EventCreateRequest createWithOrg = baseEventRequest("Blocked Explicit Create");
        createWithOrg.setOrganizerId(org.getId());
        assertThatThrownBy(() -> catalogWriter.save(createWithOrg, "u-rev-owner"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("ORGANIZER_ACCESS_DENIED");

        // Editing an event where user only has StaffAssignment(OWNER) saves event WITHOUT mutating EventOrganizer
        Event ev = events.save(Event.builder()
                .title("Existing Event")
                .primaryOrganizerId(org.getId())
                .createdBy("u-rev-owner")
                .eventStatus(EventStatus.DRAFT)
                .build());
        assignments.save(StaffAssignment.builder()
                .event(ev)
                .userId("u-rev-owner")
                .role(StaffRole.OWNER)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());

        EventCreateRequest editReq = baseEventRequest("Updated Event Title");
        editReq.setEventId(ev.getId());
        editReq.setOrganizerName("Tampered Org Name");
        editReq.setOrganizerInfo("Tampered Description");
        EventCatalogWriter.Saved saved = catalogWriter.save(editReq, "u-rev-owner");
        assertThat(saved.event().getTitle()).isEqualTo("Updated Event Title");

        EventOrganizer reloadedOrg = organizers.findById(org.getId()).orElseThrow();
        assertThat(reloadedOrg.getName()).isEqualTo("Original Org Name");
        assertThat(reloadedOrg.getDescription()).isEqualTo("Original Description");
    }

    @Test
    void unmigratedLegacyProfileWithoutActiveMembershipCannotRegainPrivilegesViaCreateFlow() {
        EventOrganizer legacy = organizers.save(EventOrganizer.builder()
                .userId("u-skipped")
                .name("Skipped Legacy Profile")
                .slug("skipped-legacy-profile")
                .status(EventOrganizerStatus.ACTIVE)
                .build());

        EventCreateRequest req = baseEventRequest("Attempt Privilege Regain");
        req.setOrganizerId(legacy.getId());
        assertThatThrownBy(() -> catalogWriter.save(req, "u-skipped"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("ORGANIZER_ACCESS_DENIED");

        assertThat(organizerMembers.findByUserId("u-skipped")).isEmpty();
    }

    @Test
    void editingAmbiguousLegacyEventWithoutOrganizerIdPreservesNullPrimaryOrganizerAndLinks() {
        EventOrganizer org1 = organizers.save(EventOrganizer.builder()
                .userId("u-legacy")
                .name("Legacy One")
                .slug("legacy-one")
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        EventOrganizer org2 = organizers.save(EventOrganizer.builder()
                .userId("u-legacy")
                .name("Legacy Two")
                .slug("legacy-two")
                .status(EventOrganizerStatus.ACTIVE)
                .build());

        Event legacyEvent = events.save(Event.builder()
                .title("Ambiguous Legacy Event")
                .primaryOrganizerId(null)
                .organizers(new java.util.ArrayList<>(List.of(org1, org2)))
                .eventStatus(EventStatus.DRAFT)
                .build());
        assignments.save(StaffAssignment.builder()
                .event(legacyEvent)
                .userId("u-legacy")
                .role(StaffRole.OWNER)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());

        EventCreateRequest editReq = baseEventRequest("Ambiguous Legacy Event Updated");
        editReq.setEventId(legacyEvent.getId());
        EventCatalogWriter.Saved saved = catalogWriter.save(editReq, "u-legacy");

        assertThat(saved.event().getTitle()).isEqualTo("Ambiguous Legacy Event Updated");
        assertThat(saved.event().getPrimaryOrganizerId()).isNull();
        assertThat(saved.event().getOrganizers())
                .extracting(EventOrganizer::getId)
                .containsExactlyInAnyOrder(org1.getId(), org2.getId());
    }

    @Test
    void publicOrganizerPostsEndpoint_excludesDraftsAndAmbiguousMultiOrgLegacyPosts() throws Exception {
        EventOrganizer org1 = organizers.save(EventOrganizer.builder()
                .userId("u-multi-owner")
                .name("Stage One")
                .slug("stage-one")
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        organizers.save(EventOrganizer.builder()
                .userId("u-multi-owner")
                .name("Stage Two")
                .slug("stage-two")
                .status(EventOrganizerStatus.ACTIVE)
                .build());

        BlogPost pubForOrg1 = createBlogPostWithRevision("pub-stage-one", "u-multi-owner", org1.getId(),
                BlogModel.PostStatus.PUBLISHED, "Bài viết Stage One", false);
        createBlogPostWithRevision("draft-stage-one", "u-multi-owner", org1.getId(),
                BlogModel.PostStatus.DRAFT, "Nháp không công khai", false);
        // Ambiguous legacy post with organizerProfileId = null owned by a user having 2 active orgs -> must NOT be attributed to org1
        createBlogPostWithRevision("ambiguous-legacy", "u-multi-owner", null,
                BlogModel.PostStatus.PUBLISHED, "Bài legacy mơ hồ", false);

        mvc.perform(get("/api/organizers/" + org1.getSlug() + "/posts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(pubForOrg1.getId()))
                .andExpect(jsonPath("$.items[0].title").value("Bài viết Stage One"));
    }

    private BlogPost createBlogPostWithRevision(String slug, String ownerUserId, String organizerProfileId,
                                                BlogModel.PostStatus status, String title, boolean deleted) {
        BlogPost post = new BlogPost();
        post.setSlug(slug);
        post.setAuthorId(ownerUserId);
        post.setAuthorType(BlogModel.AuthorType.ORGANIZER);
        post.setOrganizerId(ownerUserId);
        post.setOrganizerProfileId(organizerProfileId);
        post.setStatus(status);
        post.setPublishedAt(LocalDateTime.now().minusHours(1));
        if (deleted) {
            post.setDeletedAt(LocalDateTime.now());
        }
        post = blogPosts.save(post);

        BlogRevision rev = new BlogRevision();
        rev.setPostId(post.getId());
        rev.setVersionNumber(1);
        rev.setTitle(title);
        rev.setExcerpt("Tóm tắt " + title);
        rev.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        rev.setReadingTime(2);
        rev.setStatus(status == BlogModel.PostStatus.PUBLISHED
                ? BlogModel.RevisionStatus.APPROVED
                : BlogModel.RevisionStatus.DRAFT);
        rev.setCreatedBy(ownerUserId);
        rev = blogRevisions.save(rev);

        post.setLatestRevisionId(rev.getId());
        if (status == BlogModel.PostStatus.PUBLISHED) {
            post.setPublishedRevisionId(rev.getId());
        }
        return blogPosts.save(post);
    }

    private JsonNode seedOrganizer(String subject, String name) throws Exception {
        String userId = "u-" + subject;
        String base = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        String slug = organizers.existsBySlug(base) ? base + "-2" : base;
        EventOrganizer org = organizers.save(EventOrganizer.builder().userId(userId).name(name).slug(slug).build());
        seedMember(org.getId(), userId, OrganizerMemberRole.OWNER);
        return performJson(as(get("/api/organizer/organizations/" + org.getId()), subject), 200);
    }

    private JsonNode seedMember(String organizerId, String userId, OrganizerMemberRole role) {
        OrganizerMember member = organizerMembers.save(OrganizerMember.builder()
                .organizerId(organizerId).userId(userId).role(role).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        return json.createObjectNode().put("id", member.getId());
    }

    private static EventCreateRequest baseEventRequest(String title) {
        EventCreateRequest req = new EventCreateRequest();
        req.setTitle(title);
        req.setDescription("Desc");
        req.setStatus("DRAFT");
        req.setStartTime(LocalDateTime.now().plusDays(20));
        req.setEndTime(LocalDateTime.now().plusDays(20).plusHours(3));
        return req;
    }
}
