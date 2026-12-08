package com.knk.manyak.push.outbox

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

/**
 * remote의 발행 브로커 검사(KNK-2429). 발행기는 @ConditionalOnProperty로 이 값을 보고 뜨므로 틀린 값이면 발행기 없이 뜬다.
 * 기본값은 local 프로필만 kafka이고(yml), 그 밖에는 변수가 빠지면 빈 값이 되어 여기서 기동에 실패한다.
 * 비교는 @ConditionalOnProperty처럼 대소문자를 가리지 않는다. 릴레이가 발행기를 찾기 전에 돌도록 릴레이가 @DependsOn한다.
 */
@Component(PushBrokerCheck.BEAN)
@ConditionalOnProperty(name = ["manyak.push.mode"], havingValue = "remote")
class PushBrokerCheck(@Value("\${manyak.push.broker:}") broker: String) {
    init {
        require(BROKERS.any { it.equals(broker, ignoreCase = true) }) {
            "MANYAK_PUSH_BROKER가 필요합니다(kafka 또는 sqs). 현재 값: '$broker'"
        }
    }

    companion object {
        const val BEAN = "pushBrokerCheck"
        private val BROKERS = listOf("kafka", "sqs")
    }
}
