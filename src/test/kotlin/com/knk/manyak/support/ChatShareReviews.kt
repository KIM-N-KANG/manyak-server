package com.knk.manyak.support

import com.knk.manyak.chat.share.ChatShareReviewStore
import com.knk.manyak.chat.share.ChatShareReviewer
import java.time.Duration
import java.time.Instant

/**
 * 대기 중인 공유 검수를 지금 스레드에서 모두 돌린다(KNK-2500). test 프로파일은 폴러가 꺼져 있고 검수 클라이언트가 늘 승인하는 스텁이라,
 * 공유 열람을 검증하는 테스트는 발급 뒤 이 함수로 승인해 둔다.
 */
fun ChatShareReviewer.reviewPendingShares(store: ChatShareReviewStore) {
    store.claim(Instant.now(), Duration.ofMinutes(5), 1_000).forEach(::run)
}
