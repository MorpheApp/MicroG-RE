/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.potokens

import java.util.concurrent.TimeUnit
import kotlin.random.Random

private val FIRST_DELAY_MILLISECONDS = TimeUnit.SECONDS.toMillis(15)

// Without an answer it is most likely the connection of the device, which can work again at any time.
private val MAX_DELAY_WITHOUT_ANSWER_MILLISECONDS = TimeUnit.MINUTES.toMillis(2)
private val MAX_DELAY_MILLISECONDS = TimeUnit.MINUTES.toMillis(15)

/**
 * How long to not use the API after a request failed. The time doubles with each failure, and has a random part
 * so devices do not all ask at the same time.
 */
class ApiRetryDelay(private val random: Random = Random.Default) {
    private var failures = 0
    private var nextTime = 0L

    /** The time to wait before the next request, or 0 if the API can be used. */
    @Synchronized
    fun remaining(now: Long): Long = (nextTime - now).coerceAtLeast(0)

    @Synchronized
    fun onSuccess() {
        failures = 0
        nextTime = 0
    }

    /** @param retryAfter How long the API wants the device to wait, or 0 if it did not say. */
    @Synchronized
    fun onErrorAnswer(now: Long, retryAfter: Long) = onFailure(now, MAX_DELAY_MILLISECONDS, retryAfter)

    @Synchronized
    fun onNoAnswer(now: Long) = onFailure(now, MAX_DELAY_WITHOUT_ANSWER_MILLISECONDS, 0)

    private fun onFailure(now: Long, maxDelay: Long, retryAfter: Long) {
        // Limited, so the shift cannot overflow.
        val delay = (FIRST_DELAY_MILLISECONDS shl failures.coerceAtMost(10))
            .coerceAtMost(maxDelay)
            .coerceAtLeast(retryAfter)
        failures++
        nextTime = now + delay + random.nextLong(delay / 2)
    }
}
