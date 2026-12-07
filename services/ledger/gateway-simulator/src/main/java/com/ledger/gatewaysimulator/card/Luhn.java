package com.ledger.gatewaysimulator.card;

/** Card number shape and checksum: 12 to 19 ASCII digits passing the Luhn check. */
final class Luhn {

    private Luhn() {
    }

    static boolean valid(String number) {
        if (number == null || number.length() < 12 || number.length() > 19) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < number.length(); i++) {
            int digit = number.charAt(number.length() - 1 - i) - '0';
            if (digit < 0 || digit > 9) {
                return false;
            }
            if (i % 2 == 1) {
                digit = digit * 2 > 9 ? digit * 2 - 9 : digit * 2;
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }
}
