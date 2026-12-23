package com.sairo.be.domain.migration.service;

/** 표준 항목에 연결되지 않아 메모에 원본 열 이름과 함께 보존할 한 칸의 값이다. */
public record ImportExtraValue(String column, String value) {}
