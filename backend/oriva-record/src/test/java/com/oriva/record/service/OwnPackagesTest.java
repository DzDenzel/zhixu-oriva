package com.oriva.record.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OwnPackages 单元测试：验证自有主包、QA 变体、前缀变体与第三方包名边界。
 */
class OwnPackagesTest {

    @Test
    void recognizesCanonicalQaAndPrefixedOwnPackagesAfterTrimAndLowercase() {
        assertThat(OwnPackages.isOwn("com.oriva.app")).isTrue();
        assertThat(OwnPackages.isOwn(" COM.ORIVA.APP ")).isTrue();
        assertThat(OwnPackages.isOwn("com.oriva.req044.qa")).isTrue();
        assertThat(OwnPackages.isOwn(" com.oriva.req044.QA ")).isTrue();
        assertThat(OwnPackages.isOwn("com.oriva.app.qa")).isTrue();
        assertThat(OwnPackages.isOwn("com.oriva.app.debug")).isTrue();
        assertThat(OwnPackages.isOwn("com.oriva.app.v2.test")).isTrue();
        // Legacy v2.x package IDs remain exempted during cross-package transition.
        assertThat(OwnPackages.isOwn("com.planlock.app")).isTrue();
        assertThat(OwnPackages.isOwn(" COM.PLANLOCK.APP ")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.req044.qa")).isTrue();
        assertThat(OwnPackages.isOwn("com.planlock.app.qa")).isTrue();
    }

    @Test
    void rejectsNullBlankLookalikesAndThirdPartyPackages() {
        assertThat(OwnPackages.isOwn(null)).isFalse();
        assertThat(OwnPackages.isOwn("")).isFalse();
        assertThat(OwnPackages.isOwn("   ")).isFalse();
        assertThat(OwnPackages.isOwn("com.oriva.app2")).isFalse();
        assertThat(OwnPackages.isOwn("com.tencent.mm")).isFalse();
        assertThat(OwnPackages.isOwn("org.example.com.oriva.app")).isFalse();
    }
}
