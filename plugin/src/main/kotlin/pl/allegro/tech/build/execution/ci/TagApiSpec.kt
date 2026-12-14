package pl.allegro.tech.build.execution.ci

internal data class TagApiSpec(
    val providerName: String,
    val acceptHeader: String,
    val pageSizeParam: String,
    val pageSize: Int,
    val commitField: String,
)
