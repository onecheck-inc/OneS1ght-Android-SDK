package co.onecheck.ones1ght.android.runtime

//
//  SdkConstants.kt
//  여러 파일이 같은 값을 써야 하는 상수 — 한 곳만 바뀌어 어긋나지 않게 모아 둔다(감사 SF-C5 · iOS K15).
//
//  포팅 원본: SdkConstants.swift(iOS #55). 이름도 같다.
//

/** 서버 계약이 정한 상한. */
internal object SdkLimits {
    /** 좌표·로그 요청 하나에 실을 수 있는 최대 건수 — 서버가 넘으면 422 를 준다(사양서 §6.5). */
    const val MAX_PER_REQUEST: Int = 500
}

/**
 * 좌표 서버 전송 주기(Hz) — verify 가 `position_rate_hz` 를 안 주거나 범위 밖이면 접는 값(`SdkDefaults` 와
 * 같은 값 — 그쪽은 0.0.6 까지 공개였던 이름이다).
 */
internal object PositionRate {
    const val DEFAULT_HZ: Int = 4
    const val MIN_HZ: Int = 1
    const val MAX_HZ: Int = 100
}

/** 좌표 전송 간격(초) — verify 가 `upload_interval_sec` 를 줄 때 접는 범위. 주지 않으면 SessionCoordinator 생성자 값(60초). */
internal object UploadInterval {
    const val MIN_SEC: Int = 1
    const val MAX_SEC: Int = 60
}

/** 서버로 보내는 플랫폼 이름 — verify·좌표·존 이벤트·로그가 같은 값을 써야 콘솔이 한 기기로 묶는다. */
internal object SdkPlatform {
    const val NAME: String = "Android"
}

/** 요청 타임아웃(초). 연결·읽기·쓰기에 같은 값을 건다. */
internal object SdkTimeouts {
    /** SDK 백엔드(verify·좌표·존 이벤트·프로필·로그) — 응답이 작아 짧게 둔다. */
    const val API_SECONDS: Long = 10

    /** 공간 조회(건물·층·도면·로케이터·구역) — 도면 응답이 수백 KB 라 길게 둔다. */
    const val SPACE_SECONDS: Long = 20
}
