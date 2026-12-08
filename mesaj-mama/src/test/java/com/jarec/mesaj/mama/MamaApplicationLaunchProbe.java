package com.jarec.mesaj.mama;

public final class MamaApplicationLaunchProbe {
    private MamaApplicationLaunchProbe() {
    }

    static void main() throws java.io.IOException, java.security.GeneralSecurityException {
        try {
            MamaApplication.main();
            throw new AssertionError("Mama should reject missing environment configuration");
        } catch (IllegalArgumentException exception) {
            if (!exception.getMessage().contains("MONGODB_URI")) {
                throw exception;
            }
        }
    }
}
