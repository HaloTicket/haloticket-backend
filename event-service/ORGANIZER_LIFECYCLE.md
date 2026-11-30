# Nghiệm thu vòng đời Ban tổ chức HaloTicket

Phạm vi triển khai nằm trên nhánh `feat/blog-comments-notifications` của backend và frontend. Dữ liệu kiểm thử migration nằm trên bản sao PostgreSQL `ht_org_lifecycle_check_1130`.

## Nguyên nhân

`EventCatalogWriter` từng tạo hồ sơ BTC đang hoạt động và quan hệ chủ sở hữu khi lưu sự kiện lần đầu. Auto-save đi qua cùng đường ghi nên một biểu mẫu chưa hoàn chỉnh có thể tạo hồ sơ công khai. `EkycServiceImpl` từng cấp vai trò Organizer ngay khi xác minh danh tính thành công. Mô hình quyền sự kiện trước đó chủ yếu dựa vào các dòng phân công trực tiếp, nên quyền kế thừa từ BTC và phạm vi thu hồi chưa được áp dụng thống nhất.

## Nghiệp vụ đã triển khai

- **Tạo sự kiện.** Customer đã đăng nhập có thể mở form bốn bước, chọn BTC nếu được cấp quyền hoặc khai thông tin BTC mới ở bước Thông tin sự kiện. Form lưu thông tin khai báo, lựa chọn BTC, dữ liệu thanh toán nháp và tiến độ khôi phục trên sự kiện. eKYC được kiểm tra khi gửi duyệt. Tên và mô tả được kiểm tra khi gửi và khi duyệt. Màn tạo sự kiện khôi phục đúng khóa nháp của người đăng nhập và tạm dừng ghi khi tải dữ liệu thất bại.
- **Kiểm duyệt.** Phê duyệt đơn đăng ký mới khóa dòng sự kiện, kiểm tra trạng thái và tên trùng, tạo BTC cùng một OWNER, liên kết sự kiện và ghi lịch sử quyết định trong một giao dịch PostgreSQL. Gọi lại trên hồ sơ đã duyệt trả về hồ sơ hiện tại. Từ chối và yêu cầu chỉnh sửa giữ lý do trên hồ sơ và cho phép gửi lại. Sự kiện đang công khai giữ BTC gốc và vẫn truy cập được khi bản cập nhật bị từ chối. Yêu cầu chỉnh sửa dùng trạng thái vòng đời `REJECTED` để tương thích với màn hồ sơ hiện tại, với hành động audit và loại thông báo `CHANGES_REQUESTED` riêng.
- **Thông tin nhận tiền.** Hồ sơ BTC mới có khai thông tin nhận tiền chỉ được duyệt sau khi Payment Service xác nhận đồng bộ. Nếu lần chuyển thất bại, hồ sơ giữ dữ liệu và hiển thị trạng thái. Người nộp có thể rút và gửi lại hồ sơ để thử lại.
- **Vai trò hệ thống.** Hoàn tất eKYC chỉ ghi nhận xác minh danh tính. Sau khi duyệt BTC hoặc người nhận chấp nhận lời mời, outbox mới yêu cầu User Service cấp vai trò Organizer qua endpoint nội bộ. User Service và Event Service dùng cơ sở dữ liệu riêng. Quyền trên từng tài nguyên có hiệu lực theo quan hệ trong Event Service, còn vai trò hệ thống được đồng bộ bất đồng bộ và có retry.
- **BTC và thành viên.** Bỏ thao tác thành lập BTC độc lập. Trang BTC giữ bố cục thẻ hai cột. Tên và loại hồ sơ là trường định danh được khóa; người có quyền vẫn cập nhật logo, giới thiệu và liên hệ. OWNER và ADMIN mở được trang quản lý thành viên với bảng, tìm kiếm, lọc vai trò và trạng thái, nút mở lọc ngày và phân trang. Hành động thu hồi có xác nhận.
- **Lời mời.** Người có quyền mời theo email tài khoản đã đăng ký. Lời mời có hạn bảy ngày, chỉ tài khoản được mời có thể phản hồi, và thao tác gửi lại đổi mã liên kết. Pending, Declined, Expired và Cancelled đều không cấp quyền thành viên. Bảng lời mời giữ phiên mới nhất theo cặp BTC và tài khoản.
- **Phân công.** OWNER, ADMIN và MANAGER cấp BTC dùng quyền kế thừa trên các sự kiện thuộc BTC theo ma trận bên dưới. STAFF chỉ nhận quyền sự kiện theo dòng phân công của họ. Gỡ một phân công bảo toàn quan hệ BTC và các sự kiện khác. Thu hồi thành viên đóng các phân công gắn với BTC đó. Dòng phân công trực tiếp từ nghiệp vụ sự kiện cũ được giữ, và cơ chế mời trực tiếp cũ được giữ cho sự kiện chưa liên kết BTC.
- **Phạm vi dữ liệu.** Trang Sự kiện của tôi hiển thị thao tác dựa trên quyền trả về từ backend. Blog kiểm tra BTC đang hoạt động và quyền hiện tại khi tạo và quản lý bài gắn hồ sơ. Tương tác kiểm tra cùng BTC trên phân công. Danh sách sự kiện công khai bỏ email thành viên và dữ liệu đăng ký nháp. Trợ lý AI lấy lại phạm vi từ PostgreSQL cho mỗi yêu cầu, không dùng vai trò Organizer toàn hệ thống để chọn sự kiện. Truy vấn tài chính của AI giới hạn ở phạm vi OWNER.
- **Thông báo.** Tận dụng hàng đợi SQL, luồng thông báo và liên kết nội bộ hiện có cho đơn đã gửi, kết quả duyệt, yêu cầu chỉnh sửa, lời mời, phản hồi, đổi vai trò, phân công và thu hồi. Auto-save không tạo thông báo.

## Ma trận quyền thực tế

| Vai trò hoặc quan hệ | Hồ sơ/sự kiện | Thành viên và phân công | Nội dung và tương tác | Báo cáo và tài chính |
|---|---|---|---|---|
| Customer chưa có BTC | Tạo, lưu, theo dõi và chỉnh sửa hồ sơ của mình | Xem và phản hồi lời mời gửi cho đúng tài khoản | Tương tác công khai theo quy định hiện hành | Tài khoản cá nhân và vé đã mua |
| OWNER cấp BTC | Quản lý hồ sơ và sự kiện thuộc BTC, tạo sự kiện | Mời, quản lý, phân công, bảo vệ chủ sở hữu cuối | Quản lý Blog, đánh giá, Q&A theo BTC và sự kiện | Báo cáo và tài chính trong phạm vi chủ sở hữu |
| ADMIN cấp BTC | Chỉnh thông tin thường và quản lý sự kiện thuộc BTC | Quản lý MANAGER và STAFF, không hạ quyền OWNER/ADMIN | Quản lý Blog và tương tác theo phạm vi | Báo cáo vận hành |
| MANAGER cấp BTC | Truy cập sự kiện thuộc BTC theo vai trò MANAGER hiện có | Xem thành viên sự kiện được phép | Phản hồi và quản lý tương tác theo quyền được ánh xạ | Đơn, báo cáo vận hành, check-in theo quyền |
| STAFF cấp BTC | Truy cập sự kiện được phân công | Xem thông tin BTC có quan hệ thành viên | Theo quyền cấp sự kiện được gán | `CHECKIN_STAFF` chỉ check-in. `MANAGER` cấp sự kiện có báo cáo và đơn trong sự kiện được gán |
| Admin hệ thống | Xem xét, phê duyệt, từ chối, yêu cầu chỉnh sửa | Quyền nền tảng theo chính sách hiện có | Quyền kiểm duyệt nền tảng | Theo quyền quản trị nền tảng |

## Schema và dữ liệu cũ

- `haloticket-infrastructure/postgres/migrations/20261130_organizer_approval_lifecycle.sql` bổ sung trường hồ sơ BTC nháp, thời điểm xóa nháp mềm, khóa nháp theo người tạo, dữ liệu và trạng thái đồng bộ thanh toán nháp, cùng lịch sử quyết định trên `events`. Thêm khóa tên đăng ký trên `event_organizers`, thông tin và mã lời mời trên `organizer_members`, phạm vi BTC trên `staff_assignments` và kênh xử lý trên outbox. Giữ các quan hệ thành viên và sự kiện hiện có.
- `scripts/audit_organizer_autosave.sql` chạy read-only. Kết quả kiểm tra bản sao trả về **7 hồ sơ cần đối chiếu**, gồm cả hồ sơ thiếu thông tin có thể đang sử dụng hợp lệ. Báo cáo CSV trong thư mục tạm mang tên `haloticket-organizer-autosave-preview-1130.csv` và đánh dấu điều kiện theo từng hồ sơ.
- `scripts/quarantine_organizer_autosave.sql` mặc định rollback. Chế độ cập nhật nhận từng ID đã duyệt và yêu cầu đối chiếu ở các database vé, đơn hàng, thanh toán và tài khoản trước khi chạy. Script chỉ chuyển thông tin về bản nháp và thu hồi hồ sơ không xác minh có đúng quan hệ an toàn, giữ bản ghi để đối chiếu. Kiểm tra cả 7 hồ sơ trên bản sao cho thấy 1 hồ sơ đạt điều kiện trong Event DB. Đối chiếu read-only hồ sơ này trên các database đang dùng cho kết quả 0 đơn đặt, 0 vé, 0 loại vé, 0 lượt check-in và 0 dòng tài chính theo sự kiện. Còn 1 phân công sự kiện trực tiếp cần đối chiếu quyền trước khi áp dụng. Đường cập nhật đã được kiểm thử trong giao dịch rollback trên bản sao. Dữ liệu vận hành chưa được chuyển đổi.

## API

| API | Thay đổi |
|---|---|
| `POST /api/events` | Lưu hoặc gửi hồ sơ, nhận lựa chọn BTC, khóa nháp và thông tin đăng ký |
| `DELETE /api/events/{id}/draft` | Xóa mềm bản nháp của người tạo |
| `GET /api/events/my-events` | Phạm vi từ quan hệ thành viên, hồ sơ của người tạo, phân công và danh sách quyền theo sự kiện |
| `PATCH /api/events/{id}/approve` | Khóa hồ sơ, tạo BTC khi duyệt lần đầu, lưu audit và outbox |
| `PATCH /api/events/{id}/reject` | Nhận lý do, ghi chú và quyết định tùy chọn `CHANGES_REQUESTED` |
| `GET, POST /api/organizer/organizations` | GET trả các BTC có thành viên hợp lệ. POST độc lập trả 405 |
| `GET, PATCH /api/organizer/organizations/{id}` | Phạm vi hồ sơ và kiểm tra quyền cập nhật |
| `GET, POST /api/organizer/organizations/{id}/members` | Danh sách thành viên theo quyền quản lý. POST gửi lời mời |
| `GET /api/organizer/organizations/{id}/invitations` | Danh sách lời mời của BTC |
| `GET /api/organizer/organizations/{id}/invitations/{invitationId}` | Người nhận xem thông tin lời mời |
| `POST .../invitations/{invitationId}/respond`, `POST .../invitations/{invitationId}/manage` | Chấp nhận hoặc từ chối, gửi lại hoặc hủy |
| `PATCH, DELETE .../members/{memberId}` | Đổi vai trò, đổi trạng thái, thu hồi có kiểm tra thứ bậc |
| `GET .../members/{memberId}/assignments`, `PUT .../assignments/{eventId}` | Xem và cập nhật phân công theo đúng BTC |

## Tệp triển khai

Các đường dẫn dùng thư mục module và tên tệp để đối chiếu với diff của từng repo.

| Khu vực | Tệp chính |
|---|---|
| Backend / Event | `EventController.java`, `EventCreateRequest.java`, `EventResponse.java`, `Event.java`, `EventOrganizer.java`, `EventRepository.java`, `EventOrganizerRepository.java`, `EventCatalogWriter.java`, `EventApprovalService.java`, `EventNotificationSupport.java`, `EventResponseMapper.java`, `EventSearchService.java`, `EventService.java`, `EventServiceImpl.java` |
| Backend / Quyền và thành viên | `OrganizerManagementController.java`, `OrganizerDtos.java`, `OrganizerService.java`, `OrganizerMember.java`, `OrganizerMemberRepository.java`, `OrganizerAccessService.java`, `OrganizerPermission.java`, `OrganizerRolePermissions.java`, `StaffAssignment.java`, `StaffAssignmentRepository.java`, `EventMemberServiceImpl.java`, `MemberInvitationService.java`, `EventPermissions.java` |
| Backend / Blog và thông báo | `BlogAuthorization.java`, `BlogManagementQueryService.java`, `BlogPostService.java`, `BlogPostSpecs.java`, `BlogNotificationOutbox.java`, `BlogNotificationOutboxPublisher.java`, `NotificationAdminDirectoryClient.java`, `UserInternalServiceClient.java` |
| User Service / AI | `InternalUserController.java`, `EkycServiceImpl.java`, `ai-assistant-service/app/services/ai/scope.py` |
| Web / Tạo sự kiện và Admin | `CreateEvent.tsx`, `Step1EventInfo.tsx`, `EventEditInfo.tsx`, `EventApproval.tsx`, `EventApprovalDetail.tsx`, `EventApprovalActions.tsx`, `eventApi.ts`, `eventDraftKey.ts`, `types/event.ts` |
| Web / Organizer Center | `OrganizerLayout.tsx`, `MyEvents.tsx`, `myEventsTabs.ts`, `MyOrganizationsPage.tsx`, `OrganizationMembersPage.tsx`, `EventMembers.tsx`, `organizerProfileApi.ts`, `routes/index.tsx`, `routes/paths.ts`, `notificationTarget.ts`, `notificationTargetResolver.ts`, `management.en.json` |
| Kiểm thử | `OrganizerFoundationTest.java`, `EventDecisionNotificationTest.java`, `EventScopedAuthorizationTest.java`, `BlogAuthorizationTest.java`, `BlogWorkflowAndIsolationTest.java`, `BlogIntegrationsTest.java`, `EventSearchRepositoryTest.java`, `RepositoryQueriesTest.java`, `UserAdminAuthorizationTest.java`, `EkycServiceImplTest.java`, `test_scope_db.py`, `test_organizer_chat_db.py`, `OrganizerInteractionPhase4.test.tsx`, `EventManageChatbotWiring.test.tsx`, `MyEvents.test.tsx` |

## Kiểm thử

| Kiểm tra | Kết quả |
|---|---|
| Event Service | 221/221 test đạt, gồm khóa phê duyệt đồng thời, khôi phục nháp, đồng bộ nhận tiền, hủy lời mời, thu hồi quyền và giữ trạng thái công khai |
| User Service | 118 test đạt, không lỗi hoặc bỏ qua |
| Web | 123/123 file, 850/850 test đạt. Một lượt trước gặp lỗi thời điểm kiểm tra thẻ SEO trên trang Blog 404. Đã cập nhật test để chờ cả tiêu đề và thẻ SEO, rồi chạy lại toàn bộ |
| Build web | Thành công. Vite báo cảnh báo về tách chunk và import động dùng chung |
| ESLint các trang thay đổi chính | 0 lỗi, 2 cảnh báo dependency hook trong `CreateEvent.tsx` |
| Booking Service | 5 test quyền truy cập theo sự kiện đạt |
| Ticket Service | 25 test quyền truy cập và check-in đạt |
| Notification Service | 25 test đạt, gồm MongoDB trong database kiểm thử riêng và kiểm tra kết nối STOMP TCP thực |
| AI trên PostgreSQL | 48 test đạt, 1 test bỏ qua, gồm truy vấn phân quyền và dữ liệu đơn/vé qua cơ sở dữ liệu kiểm thử |
| Browser smoke test | Mở Organizer Center bằng dữ liệu đang chạy và chuyển từ card BTC sang trang Thành viên. Luồng tải trang thành viên báo lỗi khi gọi backend đang dùng image cũ |
| Migration PostgreSQL | Áp dụng thành công trên bản sao của `event_db` và thử chạy lại với `ON_ERROR_STOP=1` |

## Phần cần xác nhận trước khi đưa vào vận hành

- Approve và ghi outbox thuộc cùng giao dịch Event DB. Cần chạy luồng thực từ giao diện qua gateway, User Service, Keycloak và Notification Service sau khi cập nhật môi trường chạy để xác nhận thời gian đồng bộ vai trò và thông báo. Các image đang chạy vẫn dùng phiên bản trước thay đổi. Luồng đồng bộ tài khoản nhận tiền cũng cần được xác nhận cùng Payment Service trong lượt đó.
- Ticket Service và Booking Service vẫn áp dụng chính sách cache quyền đã có. Giá trị mặc định là 30 giây, riêng check-in có thể dùng bản cache tối đa 300 giây khi Event Service gián đoạn. Event Service và AI kiểm tra quyền trực tiếp. Điều chỉnh chính sách cache check-in cần phối hợp với yêu cầu duy trì soát vé tại cửa.
- Tài khoản chưa đăng ký chưa nhận được lời mời. Backend trả mã để BTC biết email cần đăng ký trước. Luồng hiện dùng thông báo trong app.
- Phần cập nhật nội dung của một sự kiện đã công khai vẫn dùng mô hình ghi lên chính sự kiện hiện có. Chưa có bảng phiên bản song song cho nội dung sự kiện chờ duyệt.
- Đổi tên và loại hồ sơ chính thức bị chặn. Chưa có màn tiếp nhận yêu cầu đổi thông tin định danh. Admin duyệt BTC dựa trên thông tin trong hồ sơ sự kiện, kết quả eKYC và đối chiếu nghiệp vụ hiện có.
- Chưa dọn 7 hồ sơ ứng viên hoặc thay đổi vai trò hệ thống lịch sử. Cần đối chiếu giao dịch và sự kiện, rồi duyệt từng hồ sơ theo báo cáo trước khi thực thi.
