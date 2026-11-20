package com.asmr.player.data.remote

import retrofit2.http.GET
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

interface AsmrApi {

    @GET("api/asmr/works")
    suspend fun works(@Query("page") page: Int = 1): WorkPageDto

    @POST("api/recommender/popular")
    suspend fun popular(@Body body: PopularRequest): WorkPageDto

    @GET("api/asmr/search")
    suspend fun search(
        @Query("query") query: String,
        @Query("page") page: Int = 1,
    ): WorkPageDto

    @GET("api/asmr/work/{id}")
    suspend fun work(@Path("id") id: Long): WorkDto

    @GET("api/asmr/tracks/{id}")
    suspend fun tracks(
        @Path("id") id: Long,
        @Query("flat") flat: Boolean = true,
    ): TrackListDto

    @GET("api/asmr/tracks/{id}")
    suspend fun trackNodes(
        @Path("id") id: Long,
        @Query("flat") flat: Boolean = false,
    ): List<TrackNodeDto>

    @GET("api/health")
    suspend fun health(): HealthDto
}
