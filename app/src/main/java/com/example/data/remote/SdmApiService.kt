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

interface PubSubApiService {
    @POST("v1/{subscription}:pull")
    suspend fun pull(
        @Header("Authorization") bearerToken: String,
        @Path("subscription", encoded = true) subscriptionPath: String,
        @Body body: PubSubPullRequest = PubSubPullRequest(),
    ): PubSubPullResponse

    @POST("v1/{subscription}:acknowledge")
    suspend fun acknowledge(
        @Header("Authorization") bearerToken: String,
        @Path("subscription", encoded = true) subscriptionPath: String,
        @Body body: PubSubAckRequest,
    )
}

object NetworkModule {
    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()
    }

    // Tuned for instant handshake: fail fast on hung sockets so 5s stream watchdog can retry immediately
    val okHttpClient: OkHttpClient by lazy {
        val builder = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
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

    val longPollOkHttpClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()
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

    val pubSubApi: PubSubApiService by lazy {
        Retrofit.Builder()
            .baseUrl("https://pubsub.googleapis.com/")
            .client(longPollOkHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(PubSubApiService::class.java)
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

