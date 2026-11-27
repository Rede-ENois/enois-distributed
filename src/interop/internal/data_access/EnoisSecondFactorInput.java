package internal.data_access;

public record EnoisSecondFactorInput(boolean valid, String challengeId, String code) {}
