package com.knk.manyak.image.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class UploadedImageObjectKeysTests {

    @Test
    fun `사용자 업로드 인물 이미지 경로를 업로드로 판정한다`() {
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/uploaded/3f25/a.webp")).isTrue()
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/uploaded/moderated/a.png")).isTrue()
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/uploaded/drafts/u/a.jpg?v=1")).isTrue()
        // CDN 주소에 경로 접두가 붙어도 같은 구간을 본다.
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.test/assets/characters/uploaded/s/a.webp")).isTrue()
    }

    @Test
    fun `생성, 오리지널, 프리셋 이미지는 업로드가 아니다`() {
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/generated/s/a_1.webp")).isFalse()
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/originals/s/a.webp")).isFalse()
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/presets/characters/a.webp")).isFalse()
        // 구간이 붙어 있지 않으면 업로드가 아니다.
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("https://cdn.manyak.app/characters/generated/uploaded.webp")).isFalse()
    }

    @Test
    fun `URL로 읽을 수 없는 값은 문자열에 업로드 구간이 있는지로 판정한다`() {
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("characters/uploaded/s/a b.webp")).isTrue()
        assertThat(UploadedImageObjectKeys.isUploadedCharacterImage("not a url")).isFalse()
    }
}
