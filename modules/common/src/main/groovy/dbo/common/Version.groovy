package dbo.common

final class Version {
    static final String DBO = '0.1.0'
    /** Bumped on incompatible controller-agent protocol changes. */
    static final int PROTOCOL = 1

    private Version() {}
}
