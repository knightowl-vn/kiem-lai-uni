package com.universe.homepage.domain.exception;

import java.util.UUID;

public class HomepageRevisionNotFoundException extends RuntimeException {

    public HomepageRevisionNotFoundException(UUID revisionId) {
        super("Không tìm thấy phiên bản trang chủ: " + revisionId);
    }
}
