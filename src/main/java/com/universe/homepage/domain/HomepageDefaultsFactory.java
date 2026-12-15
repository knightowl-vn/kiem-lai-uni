package com.universe.homepage.domain;

import java.util.EnumMap;
import java.util.Map;

/**
 * Produces exact locked HOME04 default configuration payloads (without seeding pending-rights binaries).
 */
public final class HomepageDefaultsFactory {

    private HomepageDefaultsFactory() {
    }

    public static HomepageConfigurationPayload defaultPayload() {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            scenes.put(key, defaultScene(key));
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenes);
    }

    public static HomepageSceneConfig defaultScene(HomepageSceneKey key) {
        return switch (key) {
            case HERO -> new HomepageSceneConfig(
                    HomepageSceneKey.HERO,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    key.defaultContentDesktopX(), key.defaultContentDesktopY(),
                    key.defaultContentMobileX(), key.defaultContentMobileY(),
                    "Kiếm Lai",
                    "Universe",
                    "Nhất kiếm, khai thiên.",
                    null,
                    "Khám phá",
                    null,
                    "Khung cảnh mở màn Kiếm Lai Universe với kiếm khách giữa sương núi thủy mặc.",
                    null,
                    null
            );
            case NOVEL -> new HomepageSceneConfig(
                    HomepageSceneKey.NOVEL,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    key.defaultContentDesktopX(), key.defaultContentDesktopY(),
                    key.defaultContentMobileX(), key.defaultContentMobileY(),
                    "Tiểu thuyết",
                    null,
                    null,
                    "Đọc trọn bộ nguyên tác theo từng quyển, từng chương với giao diện chữ rõ nét và lưu tiến độ khi đăng nhập.",
                    "Đọc tiểu thuyết",
                    null,
                    "Minh họa thủy mặc phân cảnh Tiểu thuyết Kiếm Lai.",
                    null,
                    null
            );
            case SCREEN -> new HomepageSceneConfig(
                    HomepageSceneKey.SCREEN,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    key.defaultContentDesktopX(), key.defaultContentDesktopY(),
                    key.defaultContentMobileX(), key.defaultContentMobileY(),
                    "Phim",
                    null,
                    null,
                    "Theo dõi phim bộ, phim lẻ hoạt hình 3D và tác phẩm chuyển thể với trình xem tập trung, sắc nét theo từng tập.",
                    "Xem phim",
                    null,
                    "Khung hình 3D điện ảnh phân cảnh Phim Kiếm Lai.",
                    null,
                    null
            );
            case WIKI -> new HomepageSceneConfig(
                    HomepageSceneKey.WIKI,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    key.defaultContentDesktopX(), key.defaultContentDesktopY(),
                    key.defaultContentMobileX(), key.defaultContentMobileY(),
                    "Wiki",
                    null,
                    null,
                    "Tra cứu nhanh nhân vật, cảnh giới, thế lực và địa danh xuyên suốt tác phẩm mà không làm đứt mạch đọc hay xem phim.",
                    "Khám phá Wiki",
                    null,
                    "Bối cảnh sơn thủy phân cảnh Wiki Kiếm Lai.",
                    null,
                    null
            );
            case COMMUNITY -> new HomepageSceneConfig(
                    HomepageSceneKey.COMMUNITY,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    key.defaultContentDesktopX(), key.defaultContentDesktopY(),
                    key.defaultContentMobileX(), key.defaultContentMobileY(),
                    "Cộng đồng",
                    null,
                    null,
                    "Nơi độc giả và người xem cùng chia sẻ cảm nhận về từng chương truyện, nhân vật và thước phim.",
                    "Tham gia cộng đồng",
                    null,
                    "Không gian gặp gỡ ấm áp phân cảnh Cộng đồng Kiếm Lai.",
                    null,
                    null
            );
            case FOOTER -> new HomepageSceneConfig(
                    HomepageSceneKey.FOOTER,
                    null, null,
                    null, null,
                    false, null, null,
                    false, null, null,
                    key.defaultFocalDesktopX(), key.defaultFocalDesktopY(),
                    key.defaultFocalMobileX(), key.defaultFocalMobileY(),
                    null, null,
                    null, null,
                    "Kiếm Lai Universe",
                    null,
                    "Nhất kiếm, khai thiên.",
                    "Không gian kết nối tiểu thuyết, phim ảnh, bách khoa tra cứu và cộng đồng người yêu thích Kiếm Lai.",
                    null,
                    "© Kiếm Lai Universe · Nhất kiếm, khai thiên.",
                    "",
                    null,
                    null
            );
        };
    }
}
