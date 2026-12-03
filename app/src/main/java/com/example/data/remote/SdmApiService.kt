package com.example.data.remote

import com.example.BuildConfig
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Body
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import java.util.concurrent.TimeUnit

interface GoogleOAuthApiService {
    @FormUrlEncoded
    @POST("oauth2/v4/token")
    suspend fun exchangeAuthorizationCode(
        @Field("client_id") clientId: String,
        @Field("client_secret") clientSecret: String?,
        @Field("code") code: String,
        @Field("code_verifier") codeVerifier: String,
        @Field("grant_type") grantType: String = "authorization_code",
        @Field("redirect_uri") redirectUri: String,
    ): OAuthTokenResponse

    @FormUrlEncoded
    @POST("oauth2/v4/token")
    suspend fun refreshAccessToken(
        @Field("client_id") clientId: String,
        @Field("client_secret") clientSecret: String?,
        @Field("refresh_token") refreshToken: String,
        @Field("grant_type") grantType: String = "refresh_token",
    ): OAuthTokenResponse
}

interface SdmApiService {
    @GET("v1/enterprises/{projectId}/devices")
    suspend fun listDevices(
        @Header("Authorization") bearerToken: String,
        @Path("projectId") projectId: String,
    ): SdmDevicesResponse

    @POST("v1/enterprises/{projectId}/devices/{deviceId}:executeCommand")
    suspend fun executeCommand(
        @Header("Authorization") bearerToken: String,
        @Path("projectId") projectId: String,
        @Path("deviceId") deviceId: String,
        @Body body: ExecuteCommandRequest,
    ): ExecuteCommandResponse
}

object NetworkModule {
    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()
    }

    // Stream commands for battery cameras wait for the camera to wake, so a short read timeout
    // aborts calls that would have succeeded and the retry starts the wake over again.
    val okHttpClient: OkHttpClient by lazy {
        val builder = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)

        if (BuildConfig.DEBUG) {
            val logging = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
                redactHeader("Authorization")
            }
            builder.addInterceptor(logging)
        }
        builder.build()
    }

    val oAuthApi: GoogleOAuthApiService by lazy {
        Retrofit.Builder()
            .baseUrl("https://www.googleapis.com/")
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(GoogleOAuthApiService::class.java)
    }

    val sdmApi: SdmApiService by lazy {
        Retrofit.Builder()
            .baseUrl("https://smartdevicemanagement.googleapis.com/")
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(SdmApiService::class.java)
    }

    suspend fun downloadEventSnapshotBytes(
        imageUrl: String,
        basicToken: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val sizedUrl = if (imageUrl.contains("width=", ignoreCase = true)) {
            imageUrl
        } else if (imageUrl.contains("?")) {
            "$imageUrl&width=720"
        } else {
            "$imageUrl?width=720"
        }
        val request = Request.Builder()
            .url(sizedUrl)
            .header("Authorization", "Basic $basicToken")
            .get()
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Snapshot download failed (HTTP ${response.code}).")
            }
            response.body?.bytes()
        }
    }
}

