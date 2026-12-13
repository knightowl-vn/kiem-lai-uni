package com.universe.wiki.application.ports;

import com.universe.wiki.application.article.query.character.WikiCharacterAliasCandidateRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterDiagnosticRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterSummaryRecord;
import com.universe.wiki.application.article.query.search.WikiArticleAliasSearchMatchDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticleDTO;
import com.universe.wiki.contracts.dto.WikiArticleDTO;
import com.universe.wiki.contracts.dto.WikiArticleEligibilitySnapshot;
import com.universe.wiki.contracts.dto.WikiArticleListItemDTO;
import com.universe.wiki.contracts.dto.WikiArticlePageDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticlePageDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticleListItemDTO;
import com.universe.wiki.domain.article.ArticleStatus;
import com.universe.wiki.domain.article.ArticleType;
import com.universe.wiki.domain.article.Slug;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Read port dành cho các truy vấn WikiArticle.
 */
public interface WikiArticleQueryPort {

    /**
     * Tra cứu snapshot thông tin trạng thái và loại bài viết tối giản theo ID.
     * Phục vụ kiểm tra tính đủ điều kiện (eligibility) mà không tải nội dung hay thông tin kiểm toán lớn.
     */
    Optional<WikiArticleEligibilitySnapshot> findEligibilityById(
            UUID articleId
    );

    /**
     * Lấy chi tiết bài viết theo ID cho trang quản trị.
     */
    Optional<WikiArticleDTO> findDetailById(
            UUID articleId
    );

    /**
     * Lấy bài viết công khai theo ID chỉ khi đang ở trạng thái PUBLISHED.
     */
    Optional<PublishedWikiArticleDTO> findPublishedById(
            UUID articleId
    );

    /**
     * Kiểm tra nhanh bài viết theo ID có đang ở trạng thái PUBLISHED hay không.
     * Tối ưu hiệu năng: không hydrate toàn bộ nội dung (content) bài viết.
     */
    boolean isPublished(
            UUID articleId
    );

    /**
     * Lấy danh sách bài viết có phân trang và bộ lọc.
     */
    WikiArticlePageDTO findPage(
            String keyword,
            ArticleType articleType,
            ArticleStatus status,
            int page,
            int size
    );

    /**
     * Lấy bài viết công khai theo loại bài và slug.
     *
     * Chỉ trả bài có trạng thái PUBLISHED.
     */
    Optional<PublishedWikiArticleDTO>
            findPublishedByArticleTypeAndSlug(
                    ArticleType articleType,
                    Slug slug
            );
    PublishedWikiArticlePageDTO findPublishedPage(
            String keyword,
            ArticleType articleType,
            int page,
            int size
    );

    /**
     * Tra cứu các bài viết đã xuất bản theo tiêu đề với thứ tự ưu tiên:
     * exact -> prefix -> contains.
     *
     * @param query từ khóa tìm kiếm đã chuẩn hóa
     * @param maxResults số lượng kết quả tối đa
     * @return danh sách bài viết đã xuất bản phù hợp
     */
    List<PublishedWikiArticleListItemDTO> findPublishedContextualMatches(
            String query,
            int maxResults
    );

    /**
     * Tra cứu các bài viết đã xuất bản theo danh xưng/biệt danh chính xác (normalized alias).
     *
     * @param normalizedAlias alias đã chuẩn hóa (lowercase, trimmed, NFC)
     * @param maxResults số lượng kết quả tối đa
     * @return danh sách bài viết đã xuất bản có alias khớp chính xác
     */
    List<PublishedWikiArticleListItemDTO> findPublishedArticlesByNormalizedAlias(
            String normalizedAlias,
            int maxResults
    );

    /**
     * Tra cứu hàng loạt thông tin rút gọn của bài viết theo danh sách ID (không lọc trạng thái xuất bản).
     *
     * @param articleIds tập hợp các UUID bài viết cần tra cứu
     * @return Map ánh xạ từ articleId sang WikiArticleListItemDTO
     */
    Map<UUID, WikiArticleListItemDTO> findListItemsByIds(
            Set<UUID> articleIds
    );

    /**
     * Tra cứu các bài viết đã xuất bản có tiêu đề khớp từ khóa đã gập dấu/Đ.
     */
    List<WikiArticleListItemDTO> findPublishedTitleSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    );

    /**
     * Tra cứu các bài viết đã xuất bản có alias khớp từ khóa đã gập dấu/Đ.
     */
    List<WikiArticleAliasSearchMatchDTO> findPublishedAliasSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    );

    /**
     * Tra cứu ứng viên bài viết nhân vật (CHARACTER) đã xuất bản theo tiêu đề gập dấu/Đ.
     * Lọc article_type = CHARACTER và status = PUBLISHED trực tiếp tại DB trước khi giới hạn số lượng.
     */
    List<WikiCharacterSummaryRecord> findPublishedCharacterTitleSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    );

    /**
     * Tra cứu ứng viên bài viết nhân vật (CHARACTER) đã xuất bản theo alias gập dấu/Đ.
     * Lọc article_type = CHARACTER và status = PUBLISHED trực tiếp tại DB trước khi phân nhóm và giới hạn.
     */
    List<WikiCharacterAliasCandidateRecord> findPublishedCharacterAliasSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    );

    /**
     * Tra cứu hàng loạt thông tin rút gọn của các bài viết nhân vật (CHARACTER) đã xuất bản theo tập UUID.
     */
    List<WikiCharacterSummaryRecord> findPublishedCharacterSummariesByIds(
            Set<UUID> articleIds
    );

    /**
     * Tra cứu hàng loạt tập UUID hiện thỏa mãn điều kiện bài viết nhân vật (CHARACTER) đã xuất bản (PUBLISHED).
     */
    Set<UUID> findPublishedCharacterIdsByIds(
            Set<UUID> articleIds
    );

    /**
     * Tra cứu hàng loạt thông tin chẩn đoán tối giản (id, title, articleType, status) theo tập UUID.
     */
    Map<UUID, WikiCharacterDiagnosticRecord> findCharacterDiagnosticsByIds(
            Set<UUID> articleIds
    );
}
