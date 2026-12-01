package com.planlock.record.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OwnPackages 单元测试：验证自有主包、QA 变体、前缀变体与第三方包名边界。
 */
class OwnPackagesTest {

    @Test
    void recognizesCanonicalQaAndPrefixedOwnPackagesAfterTrimAndLowercase() {
        assertThat(OwnPackages.isOwn("com.planlock.app")).isTrue();
        assertThat(OwnPackages.isOwn(" COM.PLANLOCK.APP ")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.req044.qa")).isTrue();
        assertThat(OwnPackages.isOwn(" com.planlock.req044.QA ")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.app.qa")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.app.debug")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.app.v2.test")).isTrue();
    }

    @Test
    void rejectsNullBlankLookalikesAndThirdPartyPackages() {
        assertThat(OwnPackages.isOwn(null)).isFalse();
        assertThat(OwnPackages.isOwn("")).isFalse();
        assertThat(OwnPackages.isOwn("   ")).isFalse();
        assertThat(OwnPackages.isOwn("com.planlock.app2")).isFalse();
        assertThat(OwnPackages.isOwn("com.tencent.mm")).isFalse();
        assertThat(OwnPackages.isOwn("org.example.com.planlock.app")).isFalse();
    }
}
