/*
 * Copyright 2015 Austin Keener, Michael Ritter, Florian Spieß, and the JDA contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.dv8tion.jda.test.restaction;

import net.dv8tion.jda.api.requests.Route;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RouteTest {
    private static final String BASE_URL = "https://discord.com/api/v10/";

    @Test
    void testSimpleUrl() {
        assertThat(Route.Users.GET_USER.compile("42").toUrl(BASE_URL)).isEqualTo(BASE_URL + "users/42");
        assertThat(Route.Users.GET_USER.compile("@me").toUrl(BASE_URL)).isEqualTo(BASE_URL + "users/@me");
        assertThat(Route.Messages.GET_MESSAGE.compile("12345", "67890").toUrl(BASE_URL))
                .isEqualTo(BASE_URL + "channels/12345/messages/67890");
    }

    @Test
    void testPathSegmentEncoding() {
        assertThat(Route.Users.GET_USER.compile("../test").toUrl(BASE_URL)).isEqualTo(BASE_URL + "users/..%2Ftest");
        assertThat(Route.Users.GET_USER.compile("..\\test").toUrl(BASE_URL)).isEqualTo(BASE_URL + "users/..%5Ctest");
        assertThat(Route.Users.GET_USER.compile("..%2Ftest").toUrl(BASE_URL)).isEqualTo(BASE_URL + "users/..%252Ftest");
    }

    @Test
    void testToHttpUrlBuildsUrlWithEncodedQueryParams() {
        Route.CompiledRoute compiled =
                Route.Messages.GET_MESSAGE_HISTORY.compile("123").withQueryParams("after", "1&limit=100");

        assertThat(compiled.toUrl(BASE_URL)).isEqualTo(BASE_URL + "channels/123/messages?after=1%26limit%3D100");
    }

    @Test
    void testCompileRejectsWrongParameterCount() {
        assertThatIllegalArgumentException()
                .isThrownBy(Route.Users.GET_USER::compile)
                .withMessageContaining("incorrect amount of parameters provided");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Route.Users.GET_USER.compile("a", "b"))
                .withMessageContaining("incorrect amount of parameters provided");
    }

    @Test
    void testCompileRejectsNullParametersArray() {
        assertThatIllegalArgumentException().isThrownBy(() -> Route.Users.GET_USER.compile((String[]) null));
    }

    @Test
    void testQueryParamsRejectsOddLengthAndTooShort() {
        Route.CompiledRoute base = Route.Messages.GET_MESSAGE_HISTORY.compile("123");

        assertThatIllegalArgumentException().isThrownBy(base::withQueryParams).withMessageContaining("at least 2");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> base.withQueryParams("limit"))
                .withMessageContaining("at least 2");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> base.withQueryParams("limit", "10", "after"))
                .withMessageContaining("multiple of 2");
    }

    @Test
    void testQueryParamsRejectsEmptyKeyAndNullValue() {
        Route.CompiledRoute base = Route.Messages.GET_MESSAGE_HISTORY.compile("123");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> base.withQueryParams("", "10"))
                .withMessageContaining("Query key");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> base.withQueryParams("limit", null))
                .withMessageContaining("Query value");
    }

    @Test
    void testMajorParameterDoesNotLeakLongInteractionToken() {
        String longToken = "this_is_a_very_long_interaction_token_that_should_not_be_logged_directly";
        Route.CompiledRoute compiled = Route.Interactions.CALLBACK.compile("123", longToken);

        String major = compiled.getMajorParameters();

        assertThat(major).contains("interaction_token=");
        assertThat(major).doesNotContain(longToken);
    }

    @Test
    void testZeroParamRouteIsCachedAndWithQueryParamsChains() {
        Route.CompiledRoute gateway1 = Route.Misc.GATEWAY.compile();
        Route.CompiledRoute gateway2 = Route.Misc.GATEWAY.compile();

        assertThat(gateway1).isSameAs(gateway2);
        assertThat(gateway1.getCompiledRoute()).isEqualTo("gateway");

        Route.CompiledRoute withQuery =
                gateway1.withQueryParams("v", "10").withQueryParams("encoding", "json", "extra", "a b");
        assertThat(withQuery.getCompiledRoute()).isEqualTo("gateway?v=10&encoding=json&extra=a%20b");

        Route.CompiledRoute c1 = Route.Messages.GET_MESSAGE_HISTORY.compile("999");
        Route.CompiledRoute c2 = Route.Messages.GET_MESSAGE_HISTORY.compile("999");
        assertThat(c1).isEqualTo(c2);
        assertThat(c1.hashCode()).isEqualTo(c2.hashCode());
    }
}
