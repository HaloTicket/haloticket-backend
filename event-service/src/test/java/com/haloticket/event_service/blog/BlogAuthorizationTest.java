package com.haloticket.event_service.blog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import com.haloticket.event_service.shared.config.JwtRoleConverter;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ma trận phân quyền Blog: kiểm tra định danh canonical qua user-service, điều kiện BTC hợp lệ,
 * phạm vi sự kiện BLOG_MANAGE cho thành viên nhiều vai trò và ranh giới Admin vs Organizer.
 */
@org.springframework.test.context.ActiveProfiles("h2test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:blogauthz;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
class BlogAuthorizationTest {

    private final ObjectMapper json = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired JwtRoleConverter converter;
    @Autowired CallerIds callerIds;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired BlogPostRepository posts;
    @Autowired BlogRevisionRepository revisions;
    @Autowired BlogRevisionTagRepository revisionTags;
    @Autowired BlogRevisionEventRepository revisionEvents;
    @Autowired BlogModerationLogRepository logs;
    @Autowired BlogCategoryRepository categories;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;

    String categoryId;
    String eventA1;
    String eventA2;
    String eventB;

    @Autowired EventOrganizerRepository organizers;

    @Autowired OrganizerMemberRepository organizationMembers;

    @BeforeEach
    void setUp() {
        logs.deleteAll();
        revisionTags.deleteAll();
        revisionEvents.deleteAll();
        posts.deleteAll();
        revisions.deleteAll();
        categories.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizationMembers.deleteAll();
        organizers.deleteAll();
        EventOrganizer organizer = organizers.save(EventOrganizer.builder().name("Approved organizer")
                .userId("u-owner-a").build());
        organizationMembers.save(OrganizerMember.builder().organizerId(organizer.getId())
                .userId("u-owner-a").role(OrganizerMemberRole.OWNER).build());
        callerIds.clear();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String subject = call.getArgument(0, String.class);
            String userId = "u-" + subject.replaceFirst("^kc-", "");
            boolean eligible = subject.equals("kc-owner-a") || subject.equals("kc-owner-b");
            return new OrganizerEligibilityResponse(eligible, userId, null, null);
        });

        Category cat = new Category();
        cat.setName("Sự kiện");
        cat.setSlug("su-kien");
        categoryId = categories.save(cat).getId();

        Event a1 = events.save(Event.builder().title("A1").eventStatus(EventStatus.LIVE).build());
        Event a2 = events.save(Event.builder().title("A2").eventStatus(EventStatus.LIVE).build());
        Event b = events.save(Event.builder().title("B").eventStatus(EventStatus.LIVE).build());
        eventA1 = a1.getId();
        eventA2 = a2.getId();
        eventB = b.getId();

        // Sự kiện A1 & A2 cùng thuộc owner-a
        assign(a1, "u-owner-a", StaffRole.OWNER, StaffAssignmentStatus.ACTIVE);
        assign(a2, "u-owner-a", StaffRole.OWNER, StaffAssignmentStatus.ACTIVE);
        // admin-a1 chỉ có BLOG_MANAGE ở A1; admin-both có BLOG_MANAGE ở cả A1 và A2
        assign(a1, "u-admin-a1", StaffRole.ADMIN, StaffAssignmentStatus.ACTIVE);
        assign(a1, "u-admin-both", StaffRole.ADMIN, StaffAssignmentStatus.ACTIVE);
        assign(a2, "u-admin-both", StaffRole.ADMIN, StaffAssignmentStatus.ACTIVE);
        // MANAGER, CHECKIN_STAFF và thành viên bị REVOKED không có BLOG_MANAGE
        assign(a1, "u-mgr-a1", StaffRole.MANAGER, StaffAssignmentStatus.ACTIVE);
        assign(a1, "u-chk-a1", StaffRole.CHECKIN_STAFF, StaffAssignmentStatus.ACTIVE);
        assign(a1, "u-rev-a1", StaffRole.ADMIN, StaffAssignmentStatus.REVOKED);
        // Sự kiện B thuộc owner-b
        assign(b, "u-owner-b", StaffRole.OWNER, StaffAssignmentStatus.ACTIVE);
    }

    private void assign(Event event, String userId, StaffRole role, StaffAssignmentStatus status) {
        assignments.save(StaffAssignment.builder().event(event).userId(userId).role(role).status(status).build());
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String who) {
        if (who == null) return request;
        List<String> roles = who.equals("root") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
        Jwt jwt = Jwt.withTokenValue("kc-" + who).header("alg", "none").subject("kc-" + who).claim("roles", roles).build();
        return request.with(authentication(converter.convert(jwt))).header("Authorization", "kc-" + who);
    }

    private static Map<String, Object> doc(String text) {
        return Map.of("type", "doc", "content", List.of(
                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", text)))));
    }

    @Test
    void enforcesOrganizerEligibilityAndEventScopedBlogManagePermissions() throws Exception {
        // Người không đủ điều kiện BTC không được tạo bài tự do (không gắn sự kiện)
        mvc.perform(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "Bài tự do", "content", doc("Nội dung")))), "stranger"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.code").value("BLOG_ORGANIZER_NOT_ELIGIBLE"));

        // MANAGER, CHECKIN_STAFF và REVOKED không được tạo bài gắn sự kiện A1
        for (String denied : List.of("mgr-a1", "chk-a1", "rev-a1", "owner-b")) {
            mvc.perform(as(post("/api/organizer/blog/posts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of(
                            "title", "Bài của " + denied,
                            "content", doc("Nội dung"),
                            "relatedEventIds", List.of(eventA1)))), denied))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.data.code").value("BLOG_EVENT_FORBIDDEN"));
        }

        // Thành viên ADMIN của A1 (không phải BTC hợp lệ) tạo được bài gắn A1; chủ sở hữu ổn định là u-owner-a
        JsonNode memberPost = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài của admin sự kiện A1",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung cho A1"),
                        "categoryId", categoryId,
                        "relatedEventIds", List.of(eventA1)))), "admin-a1"), 201);

        String postId = memberPost.at("/data/id").asText();
        String revId = memberPost.at("/data/latestRevision/id").asText();
        long revVersion = memberPost.at("/data/latestRevision/version").asLong();
        assertThat(memberPost.at("/data/organizerId").asText()).isEqualTo("u-owner-a");
        assertThat(memberPost.at("/data/authorId").asText()).isEqualTo("u-admin-a1");

        // Không cho phép admin-a1 lợi dụng PATCH để gắn thêm sự kiện B ngoài phạm vi quyền
        mvc.perform(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", revVersion,
                        "relatedEventIds", List.of(eventA1, eventB)))), "admin-a1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.code").value("BLOG_EVENT_FORBIDDEN"));

        // Người ngoài (owner-b, mgr-a1, stranger) đọc bài của owner-a nhận 404 (chống dò ID)
        for (String outsider : List.of("owner-b", "mgr-a1", "chk-a1", "rev-a1", "stranger")) {
            mvc.perform(as(get("/api/organizer/blog/posts/" + postId), outsider)).andExpect(status().isNotFound());
        }

        // Bài gắn nhiều sự kiện (A1 + A2): admin-a1 chỉ có quyền trên A1 nên không xem/sửa được; admin-both có quyền cả hai thì được
        JsonNode multiEventPost = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài gắn A1 và A2",
                        "content", doc("Nội dung hai sự kiện"),
                        "relatedEventIds", List.of(eventA1, eventA2)))), "owner-a"), 201);
        String multiId = multiEventPost.at("/data/id").asText();

        mvc.perform(as(get("/api/organizer/blog/posts/" + multiId), "admin-a1")).andExpect(status().isNotFound());
        mvc.perform(as(get("/api/organizer/blog/posts/" + multiId), "admin-both")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(multiId));

        // Lọc theo eventId trong danh sách quản lý trả đúng phạm vi từng người gọi
        mvc.perform(as(get("/api/organizer/blog/posts").param("eventId", eventA1), "admin-a1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(postId));

        mvc.perform(as(get("/api/organizer/blog/posts").param("eventId", eventA1), "admin-both"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(2));
    }

    @Test
    void enforcesAdminAndOrganizerBoundaries() throws Exception {
        // /api/admin/blog/** yêu cầu ROLE_ADMIN
        mvc.perform(get("/api/admin/blog/posts")).andExpect(status().isUnauthorized());
        mvc.perform(as(get("/api/admin/blog/posts"), "owner-a")).andExpect(status().isForbidden());
        mvc.perform(as(get("/api/admin/blog/posts"), "root")).andExpect(status().isOk());

        // BTC tạo bài nháp -> Admin không được sửa đè nội dung bài của BTC và không được publish trực tiếp bản nháp BTC
        JsonNode orgPost = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài nháp BTC",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung BTC"),
                        "categoryId", categoryId))), "owner-a"), 201);
        String orgPostId = orgPost.at("/data/id").asText();
        String orgRevId = orgPost.at("/data/latestRevision/id").asText();
        long orgRevVersion = orgPost.at("/data/latestRevision/version").asLong();

        mvc.perform(as(patch("/api/admin/blog/posts/" + orgPostId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", orgRevId,
                        "expectedVersion", orgRevVersion,
                        "title", "Admin tự sửa"))), "root"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.code").value("BLOG_ORGANIZER_POST_READONLY"));

        mvc.perform(as(post("/api/admin/blog/posts/" + orgPostId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", orgRevId,
                        "expectedVersion", orgRevVersion))), "root"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.code").value("BLOG_ORGANIZER_POST_NEEDS_SUBMISSION"));

        // Admin tạo bài chính thức -> BTC không thể truy cập qua /api/organizer/blog/posts
        JsonNode adminPost = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài chính thức Admin",
                        "content", doc("Nội dung chính thức")))), "root"), 201);
        mvc.perform(as(get("/api/organizer/blog/posts/" + adminPost.at("/data/id").asText()), "owner-a"))
                .andExpect(status().isNotFound());
    }

    private JsonNode performJson(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }
}
