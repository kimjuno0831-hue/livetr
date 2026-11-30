package com.jun.galweather

data class Gallery(
    val id: String,
    val type: String,        // mgallery / major / mini
    val name: String,        // 화면 표시용
    val description: String, // 요약 프롬프트에 넣는 갤러리 성격 설명
) {
    /** DB·상태 저장용 키 */
    val key: String get() = "$type/$id"
    val enabledPrefKey: String get() = "gal_on_$id"
    val notifyId: Int get() = id.hashCode() and 0x7fffffff
}

object Galleries {
    val ALL = listOf(
        Gallery(
            "lobotomycorporation", "mgallery", "로보토미 코퍼레이션",
            "프로젝트 문의 게임(로보토미 코퍼레이션, 라이브러리 오브 루이나, 림버스 컴퍼니) 전반을 이야기하는 갤러리"
        ),
        Gallery(
            "projectmooninternet", "mgallery", "프로젝트문 인방",
            "프로젝트 문 게임을 방송하는 인터넷 방송인(스트리머)과 그 방송에 대해 이야기하는 갤러리"
        ),
    )

    fun byKey(key: String?): Gallery? = ALL.firstOrNull { it.key == key }
}
