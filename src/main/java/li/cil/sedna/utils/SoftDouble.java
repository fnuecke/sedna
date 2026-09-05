package li.cil.sedna.utils;

/**
 * Software implementation of double precision floating point operations according to IEEE754.
 * <p>
 * Unlike Java, this supports different rounding modes and exposes exceptions via a flags register.
 */
public final class SoftDouble {
    public static final int FLAG_INEXACT = SoftFloat.FLAG_INEXACT; // Inexact.
    public static final int FLAG_UNDERFLOW = SoftFloat.FLAG_UNDERFLOW; // Underflow.
    public static final int FLAG_OVERFLOW = SoftFloat.FLAG_OVERFLOW; // Overflow.
    public static final int FLAG_DIV_ZERO = SoftFloat.FLAG_DIV_ZERO; // Division by zero.
    public static final int FLAG_INVALID = SoftFloat.FLAG_INVALID; // Invalid operation.

    // NB: The flag bits must match the the RISC-V ones.
    public static final byte RM_RNE = SoftFloat.RM_RNE; // Round to nearest, ties to even.
    public static final byte RM_RTZ = SoftFloat.RM_RTZ; // Round towards zero.
    public static final byte RM_RDN = SoftFloat.RM_RDN; // Round down (towards negative infinity).
    public static final byte RM_RUP = SoftFloat.RM_RUP; // Round up (towards positive infinity).
    public static final byte RM_RMM = SoftFloat.RM_RMM; // Round to nearest, ties to max magnitude.

    public static final int FCLASS_NEGINF = SoftFloat.FCLASS_NEGINF; // Negative infinity.
    public static final int FCLASS_NEGNORM = SoftFloat.FCLASS_NEGNORM; // Negative normal number.
    public static final int FCLASS_NEGSUBN = SoftFloat.FCLASS_NEGSUBN; // Negative subnormal number.
    public static final int FCLASS_NEGZERO = SoftFloat.FCLASS_NEGZERO; // Negative zero.
    public static final int FCLASS_POSZERO = SoftFloat.FCLASS_POSZERO; // Positive zero.
    public static final int FCLASS_POSSUBN = SoftFloat.FCLASS_POSSUBN; // Positive subnormal number.
    public static final int FCLASS_POSNORM = SoftFloat.FCLASS_POSNORM; // Positive normal number.
    public static final int FCLASS_POSINF = SoftFloat.FCLASS_POSINF; // Positive infinity.
    public static final int FCLASS_SNAN = SoftFloat.FCLASS_SNAN; // Signaling NaN.
    public static final int FCLASS_QNAN = SoftFloat.FCLASS_QNAN; // Quiet NaN.

    public static final int SIZE = Double.SIZE;
    public static final int EXPONENT_SIZE = 11;
    public static final int MANTISSA_SIZE = 52;

    public static final long SIGN_MASK = 1L << (SIZE - 1);
    public static final int EXPONENT_MASK = (1 << EXPONENT_SIZE) - 1;
    public static final long MANTISSA_MASK = (1L << MANTISSA_SIZE) - 1;
    public static final int BIAS = EXPONENT_MASK / 2;

    private static final int INTERNAL_MANTISSA_SIZE = SIZE - 2;
    private static final int RND_SIZE = INTERNAL_MANTISSA_SIZE - MANTISSA_SIZE;
    private static final long MANTISSA_IMPLICIT_BIT = 1L << MANTISSA_SIZE;

    private static final long QUIET_NAN_MASK = 1L << (MANTISSA_SIZE - 1);
    private static final long QUIET_NAN = (Integer.toUnsignedLong(EXPONENT_MASK) << MANTISSA_SIZE) | QUIET_NAN_MASK;

    public final SoftFloat.Flags flags;

    public SoftDouble() {
        flags = new SoftFloat.Flags();
    }

    public SoftDouble(final SoftFloat.Flags flags) {
        this.flags = flags;
    }

    public static long nan() {
        return QUIET_NAN;
    }

    public static boolean isNaN(final long a) {
        return ((a >>> MANTISSA_SIZE) & EXPONENT_MASK) == EXPONENT_MASK
                && (a & MANTISSA_MASK) != 0;
    }

    public static boolean isInfinity(final long a) {
        return ((a >>> MANTISSA_SIZE) & EXPONENT_MASK) == EXPONENT_MASK
                && (a & MANTISSA_MASK) == 0;
    }

    public int sign(final long a) {
        if (isNaN(a)) {
            if (isSignalingNaN(a)) {
                flags.raise(FLAG_INVALID);
            }
            return 0;
        }
        return (a & SIGN_MASK) == 0 ? 1 : -1;
    }

    public long neg(final long a) {
        if (isNaN(a)) {
            if (isSignalingNaN(a)) {
                flags.raise(FLAG_INVALID);
            }
            return nan();
        }
        return a ^ SIGN_MASK;
    }

    public long add(long a, long b, final int rm) {
        // Make sure a is the larger of the two. This way we can unify NaN and Infinity detection.
        if ((a & ~SIGN_MASK) < (b & ~SIGN_MASK)) {
            final long tmp = a;
            a = b;
            b = tmp;
        }

        final int signA = getSign(a);
        final int signB = getSign(b);
        int exponentA = getExponent(a);
        int exponentB = getExponent(b);
        long mantissaA = getMantissa(a) << 3;
        long mantissaB = getMantissa(b) << 3;

        if (exponentA == EXPONENT_MASK) { // NaN or Infinity
            if (mantissaA != 0) { // NaN
                if (isSignalingNaN(a) || isSignalingNaN(b)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else if (exponentB == EXPONENT_MASK  // -inf + inf. b cannot be NaN if a is not NaN because we sorted the
                    && signA != signB) {        // two up top, and NaN > Infinity when excluding the sign bit.
                flags.raise(FLAG_INVALID);
                return nan();
            } else { // Infinity
                return a;
            }
        }

        if (exponentA == 0) { // subnormal or zero
            exponentA = 1;
        } else { // normal, make implicit leading 1 explicit
            mantissaA |= MANTISSA_IMPLICIT_BIT << 3;
        }

        if (exponentB == 0) { // subnormal or zero
            exponentB = 1;
        } else { // normal, make implicit leading 1 explicit
            mantissaB |= MANTISSA_IMPLICIT_BIT << 3;
        }

        mantissaB = shiftRightAndJam(mantissaB, exponentA - exponentB);
        final int sign;
        final long mantissa;
        if (signA == signB) {
            mantissa = mantissaA + mantissaB;
            sign = signA;
        } else {
            mantissa = mantissaA - mantissaB;
            if (mantissa == 0) {
                sign = rm == RM_RDN ? 1 : 0;
            } else {
                sign = signA;
            }
        }

        final int exponent = exponentA + (RND_SIZE - 3);

        return normalize(sign, exponent, mantissa, rm, flags);
    }

    public long sub(final long a, final long b, final int rm) {
        return add(a, neg(b), rm);
    }

    public long mul(final long a, final long b, final int rm) {
        final int signA = getSign(a);
        final int signB = getSign(b);
        int exponentA = getExponent(a);
        int exponentB = getExponent(b);
        long mantissaA = getMantissa(a);
        long mantissaB = getMantissa(b);

        final int sign = signA ^ signB;

        if (exponentA == EXPONENT_MASK || exponentB == EXPONENT_MASK) {
            if (isNaN(a) || isNaN(b)) { // nan * b || a * nan
                if (isSignalingNaN(a) || isSignalingNaN(b)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else {
                // inf * b || a * inf
                if ((exponentA == EXPONENT_MASK && (exponentB == 0 && mantissaB == 0)) ||
                        (exponentB == EXPONENT_MASK && (exponentA == 0 && mantissaA == 0))) {
                    // inf * 0 || 0 * inf
                    flags.raise(FLAG_INVALID);
                    return nan();
                } else {
                    return pack(sign, EXPONENT_MASK, 0);
                }
            }
        }

        if (exponentA == 0) {
            if (mantissaA == 0) { // 0 * b
                return pack(sign, 0, 0);
            } else { // subnormal
                final int shift = subnormalShift(mantissaA);
                exponentA = 1 - shift;
                mantissaA <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaA |= MANTISSA_IMPLICIT_BIT;
        }
        if (exponentB == 0) {
            if (mantissaB == 0) { // a * 0
                return pack(sign, 0, 0);
            } else { // subnormal
                final int shift = subnormalShift(mantissaB);
                exponentB = 1 - shift;
                mantissaB <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaB |= MANTISSA_IMPLICIT_BIT;
        }

        final int exponent = exponentA + exponentB - (1 << (EXPONENT_SIZE - 1)) + 2;

        final long am = mantissaA << RND_SIZE;
        final long bm = mantissaB << (RND_SIZE + 1);
        final long mantissa = unsignedMultiplyHigh(am, bm) | (am * bm != 0 ? 1 : 0);

        return normalize(sign, exponent, mantissa, rm, flags);
    }

    public long muladd(final long a, final long b, final long c, final int rm) {
        final int signA = getSign(a);
        final int signB = getSign(b);
        int signC = getSign(c);
        int exponentA = getExponent(a);
        int exponentB = getExponent(b);
        int exponentC = getExponent(c);
        long mantissaA = getMantissa(a);
        long mantissaB = getMantissa(b);
        long mantissaC = getMantissa(c);

        int sign = signA ^ signB;

        if (exponentA == EXPONENT_MASK || exponentB == EXPONENT_MASK || exponentC == EXPONENT_MASK) {
            if (isNaN(a) || isNaN(b) || isNaN(c)) { // nan * b + c || a * nan + c || a * b + nan
                if (isSignalingNaN(a) || isSignalingNaN(b) || isSignalingNaN(c)
                        // inf * 0 is invalid even when the addend is a quiet NaN.
                        || (exponentA == EXPONENT_MASK && mantissaA == 0 && exponentB == 0 && mantissaB == 0)
                        || (exponentB == EXPONENT_MASK && mantissaB == 0 && exponentA == 0 && mantissaA == 0)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else {
                // inf * b + c || a * inf + c || a * b + inf
                if ((exponentA == EXPONENT_MASK && (exponentB == 0 && mantissaB == 0)) || // inf * 0 + c
                        (exponentB == EXPONENT_MASK && (exponentA == 0 && mantissaA == 0)) || // 0 * inf + c
                        (exponentA == EXPONENT_MASK || exponentB == EXPONENT_MASK) && // a = inf || b = inf
                                (exponentC == EXPONENT_MASK && sign != signC)) { // c = inf && sign(c) != sign(a*b)
                    flags.raise(FLAG_INVALID);
                    return nan();
                } else if (exponentC == EXPONENT_MASK) {
                    return pack(signC, EXPONENT_MASK, 0);
                } else {
                    return pack(sign, EXPONENT_MASK, 0);
                }
            }
        }

        if (exponentA == 0) {
            if (mantissaA == 0) { // 0 * b + c
                if (exponentC == 0 && mantissaC == 0) { // 0 * b + 0
                    if (signC != sign) {
                        return pack(rm == RM_RDN ? 1 : 0, 0, 0);
                    } else {
                        return pack(sign, 0, 0);
                    }
                } else { // 0 * b + c, c != 0
                    return c;
                }
            } else { // subnormal
                final int shift = subnormalShift(mantissaA);
                exponentA = 1 - shift;
                mantissaA <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaA |= MANTISSA_IMPLICIT_BIT;
        }

        if (exponentB == 0) {
            if (mantissaB == 0) { // a * 0 + c
                if (exponentC == 0 && mantissaC == 0) { // a * 0 + 0
                    if (signC != sign) {
                        return pack(rm == RM_RDN ? 1 : 0, 0, 0);
                    } else {
                        return pack(sign, 0, 0);
                    }
                } else { // a * 0 + c, c != 0
                    return c;
                }
            } else { // subnormal
                final int shift = subnormalShift(mantissaB);
                exponentB = 1 - shift;
                mantissaB <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaB |= MANTISSA_IMPLICIT_BIT;
        }

        int exponent = exponentA + exponentB - (1 << EXPONENT_SIZE - 1) + 3;

        final long am = mantissaA << RND_SIZE;
        final long bm = mantissaB << RND_SIZE;
        long mantissa0 = am * bm;
        long mantissa1 = unsignedMultiplyHigh(am, bm);
        if (mantissa1 < (1L << (SIZE - 3))) {
            mantissa1 = (mantissa1 << 1) | (mantissa0 >>> (SIZE - 1));
            mantissa0 = mantissa0 << 1;
            exponent--;
        }

        if (exponentC == 0) {
            if (mantissaC == 0) { // a * b + 0
                // NB: Fold the low word into the sticky bit; dropping it loses the inexactness of
                //     the product, breaking directed rounding and the inexact flag.
                return normalize(sign, exponent, mantissa1 | (mantissa0 != 0 ? 1 : 0), rm, flags);
            } else { // subnormal
                final int shift = subnormalShift(mantissaC);
                exponentC = 1 - shift;
                mantissaC <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaC |= MANTISSA_IMPLICIT_BIT;
        }

        exponentC++;
        long mantissaC0 = 0;
        long mantissaC1 = mantissaC << (RND_SIZE - 1);

        if (!(exponent > exponentC || (exponent == exponentC && mantissa1 >= mantissaC1))) {
            long tmp = mantissa0;
            mantissa0 = mantissaC0;
            mantissaC0 = tmp;

            tmp = mantissa1;
            mantissa1 = mantissaC1;
            mantissaC1 = tmp;

            int tmpi = exponent;
            exponent = exponentC;
            exponentC = tmpi;

            tmpi = sign;
            sign = signC;
            signC = tmpi;
        }

        final int shift = exponent - exponentC;
        if (shift >= 2 * SIZE) {
            mantissaC0 = (mantissaC0 | mantissaC1) != 0 ? 1 : 0;
            mantissaC1 = 0;
        } else if (shift >= SIZE + 1) {
            mantissaC0 = shiftRightAndJam(mantissaC1, shift - SIZE) | (mantissaC0 != 0 ? 1 : 0);
            mantissaC1 = 0;
        } else if (shift == SIZE) {
            mantissaC0 = mantissaC1 | (mantissaC0 != 0 ? 1 : 0);
            mantissaC1 = 0;
        } else if (shift != 0) {
            mantissaC0 = (mantissaC1 << (SIZE - shift)) | (mantissaC0 >>> shift) | ((mantissaC0 & ((1L << shift) - 1)) != 0 ? 1 : 0);
            mantissaC1 = mantissaC1 >>> shift;
        }

        if (sign == signC) {
            mantissa0 += mantissaC0;
            mantissa1 += mantissaC1 + (Long.compareUnsigned(mantissa0, mantissaC0) < 0 ? 1 : 0);
        } else {
            final long tmp = mantissa0;
            mantissa0 -= mantissaC0;
            mantissa1 = mantissa1 - mantissaC1 - (Long.compareUnsigned(mantissa0, tmp) > 0 ? 1 : 0);
            if ((mantissa0 | mantissa1) == 0) {
                sign = (rm == RM_RDN) ? 1 : 0;
            }
        }

        return normalize(sign, exponent, mantissa0, mantissa1, rm, flags);
    }

    public long mulsub(final long a, final long b, final long c, final int rm) {
        return muladd(a, b, neg(c), rm);
    }

    public long div(final long a, final long b, final int rm) {
        final int signA = getSign(a);
        final int signB = getSign(b);
        int exponentA = getExponent(a);
        int exponentB = getExponent(b);
        long mantissaA = getMantissa(a);
        long mantissaB = getMantissa(b);

        final int sign = signA ^ signB;

        if (exponentA == EXPONENT_MASK || exponentB == EXPONENT_MASK) {
            if (isNaN(a) || isNaN(b)) { // nan / b || a / nan
                if (isSignalingNaN(a) || isSignalingNaN(b)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else if (exponentA == EXPONENT_MASK && exponentB == EXPONENT_MASK) { // inf / inf
                flags.raise(FLAG_INVALID);
                return nan();
            } else if (exponentA == EXPONENT_MASK) { // inf / b
                return pack(sign, EXPONENT_MASK, 0);
            } else { // a / inf
                return pack(sign, 0, 0);
            }
        }

        if (exponentB == 0) {
            if (mantissaB == 0) { // a / 0
                if (exponentA == 0 && mantissaA == 0) { // 0 / 0 => NaN
                    flags.raise(FLAG_INVALID);
                    return nan();
                } else { // a / 0, a != 0 => Infinity
                    flags.raise(FLAG_DIV_ZERO);
                    return pack(sign, EXPONENT_MASK, 0);
                }
            } else { // subnormal
                final int shift = subnormalShift(mantissaB);
                exponentB = 1 - shift;
                mantissaB <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaB |= MANTISSA_IMPLICIT_BIT;
        }
        if (exponentA == 0) {
            if (mantissaA == 0) { // 0 / b
                return pack(sign, 0, 0);
            } else { // subnormal
                final int shift = subnormalShift(mantissaA);
                exponentA = 1 - shift;
                mantissaA <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaA |= MANTISSA_IMPLICIT_BIT;
        }

        final int exponent = exponentA - exponentB + (1 << (EXPONENT_SIZE - 1)) - 1;

        final long divisor = mantissaB << 2;
        final long quotient = divideUnsigned128(mantissaA, divisor);
        // The remainder is -(quotient * divisor) mod 2^64, so it is non-zero iff that product is.
        final long mantissa = quotient | (quotient * divisor != 0 ? 1 : 0);

        return normalize(sign, exponent, mantissa, rm, flags);
    }

    public long sqrt(final long a, final int rm) {
        final int signA = getSign(a);
        int exponentA = getExponent(a);
        long mantissaA = getMantissa(a);

        if (exponentA == EXPONENT_MASK) {
            if (isNaN(a)) { // NaN
                if (isSignalingNaN(a)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else if (signA == 1) { // a is negative
                flags.raise(FLAG_INVALID);
                return nan();
            } else { // Infinity
                return a;
            }
        }

        if (signA == 1) { // a is negative
            if (exponentA == 0 && mantissaA == 0) { // -0
                return a;
            } else {
                flags.raise(FLAG_INVALID);
                return nan();
            }
        }

        if (exponentA == 0) {
            if (mantissaA == 0) { // zero
                return pack(0, 0, 0);
            } else { // subnormal
                final int shift = subnormalShift(mantissaA);
                exponentA = 1 - shift;
                mantissaA <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissaA |= MANTISSA_IMPLICIT_BIT;
        }

        exponentA -= BIAS;

        if ((exponentA & 1) != 0) {
            exponentA--;
            mantissaA = mantissaA << 1;
        }

        exponentA = (exponentA >> 1) + BIAS;
        mantissaA = mantissaA << (SIZE - 4 - MANTISSA_SIZE);

        return normalize(signA, exponentA, sqrtAndJam(mantissaA), rm, flags);
    }

    public long min(final long a, final long b) {
        if (isNaN(a) || isNaN(b)) {
            return handleMinMaxNaN(a, b);
        }

        final int signA = getSign(a);
        final int signB = getSign(b);

        if (signA != signB) {
            if (signA != 0) { // a is negative, b is positive
                return a;
            } else { // b is negative, a is positive
                return b;
            }
        } else {
            if ((Long.compareUnsigned(a, b) < 0) ^ (signA != 0)) {
                return a; // a < b if a, b positive || b <= a if a, b negative
            } else {
                return b;
            }
        }
    }

    public long max(final long a, final long b) {
        if (isNaN(a) || isNaN(b)) {
            return handleMinMaxNaN(a, b);
        }

        final int signA = getSign(a);
        final int signB = getSign(b);

        if (signA != signB) {
            if (signA != 0) { // a is negative, b is positive
                return b;
            } else { // b is negative, a is positive
                return a;
            }
        } else {
            if ((Long.compareUnsigned(a, b) < 0) ^ (signA != 0)) {
                return b; // a < b if a, b positive || b <= a if a, b negative
            } else {
                return a;
            }
        }
    }

    public boolean equals(final long a, final long b) {
        if (isNaN(a) || isNaN(b)) {
            if (isSignalingNaN(a) || isSignalingNaN(b)) {
                flags.raise(FLAG_INVALID);
            }
            return false;
        }

        if (((a | b) << 1) == 0) { // -0 || 0
            return true;
        }

        return a == b;
    }

    public boolean lessOrEqual(final long a, final long b) {
        if (isNaN(a) || isNaN(b)) {
            flags.raise(FLAG_INVALID);
            return false;
        }

        final int signA = getSign(a);
        final int signB = getSign(b);

        if (signA != signB) {
            return (signA != 0) // a negative, b positive
                    || (((a | b) << 1) == 0); // a = b = 0 with -0 = 0
        } else {
            if (signA != 0) {
                return a >= b;
            } else {
                return a <= b;
            }
        }
    }

    public boolean lessThan(final long a, final long b) {
        if (isNaN(a) || isNaN(b)) {
            flags.raise(FLAG_INVALID);
            return false;
        }

        final int signA = getSign(a);
        final int signB = getSign(b);

        if (signA != signB) {
            return (signA != 0) // a negative, b positive
                    && (((a | b) << 1) != 0); // a != 0 || b != 0
        } else {
            if (signA != 0) {
                return a > b;
            } else {
                return a < b;
            }
        }
    }

    public int classify(final long a) {
        final int signA = getSign(a);
        final int exponentA = getExponent(a);
        final long mantissaA = getMantissa(a);

        if (exponentA == EXPONENT_MASK) {
            if (mantissaA == 0) { // Infinity
                if (signA != 0) {
                    return FCLASS_NEGINF;
                } else {
                    return FCLASS_POSINF;
                }
            } else { // NaN
                if ((mantissaA & QUIET_NAN_MASK) != 0) {
                    return FCLASS_QNAN;
                } else {
                    return FCLASS_SNAN;
                }
            }
        } else if (exponentA == 0) {
            if (mantissaA == 0) { // zero
                if (signA != 0) {
                    return FCLASS_NEGZERO;
                } else {
                    return FCLASS_POSZERO;
                }
            } else { // subnormal
                if (signA != 0) {
                    return FCLASS_NEGSUBN;
                } else {
                    return FCLASS_POSSUBN;
                }
            }
        } else { // normal number
            if (signA != 0) {
                return FCLASS_NEGNORM;
            } else {
                return FCLASS_POSNORM;
            }
        }
    }

    public long intToDouble(final int a, final int rm) {
        return longToDouble(a, rm, false);
    }

    public long unsignedIntToDouble(final int a, final int rm) {
        return longToDouble(Integer.toUnsignedLong(a), rm, true);
    }

    public int doubleToInt(final long a, final int rm) {
        return (int) doubleToLong(a, rm, Integer.SIZE, false);
    }

    public int doubleToUnsignedInt(final long a, final int rm) {
        return (int) doubleToLong(a, rm, Integer.SIZE, true);
    }

    public long longToDouble(final long a, final int rm) {
        return longToDouble(a, rm, false);
    }

    public long unsignedLongToDouble(final long a, final int rm) {
        return longToDouble(a, rm, true);
    }

    public long doubleToLong(final long a, final int rm) {
        return doubleToLong(a, rm, Long.SIZE, false);
    }

    public long doubleToUnsignedLong(final long a, final int rm) {
        return doubleToLong(a, rm, Long.SIZE, true);
    }

    public int doubleToFloat(final long a, final int rm) {
        final int sign = getSign(a);
        int exponent = getExponent(a);
        long mantissa = getMantissa(a);

        if (exponent == EXPONENT_MASK) {
            if (mantissa != 0) { // NaN
                if (isSignalingNaN(a)) {
                    flags.raise(FLAG_INVALID);
                }
                return SoftFloat.nan();
            } else { // Infinity
                return SoftFloat.pack(sign, SoftFloat.EXPONENT_MASK, 0);
            }
        }
        if (exponent == 0) {
            if (mantissa == 0) { // zero
                return SoftFloat.pack(sign, 0, 0);
            } else { // subnormal
                final int shift = subnormalShift(mantissa);
                exponent = 1 - shift;
                mantissa <<= shift;
            }
        } else { // normal, make implicit leading 1 explicit
            mantissa |= MANTISSA_IMPLICIT_BIT;
        }

        return SoftFloat.normalize(sign,
                // make exponent relative to new bias
                exponent + (SoftFloat.BIAS - BIAS),
                // left align to implicit leading bit
                (int) shiftRightAndJam(mantissa, MANTISSA_SIZE - SoftFloat.INTERNAL_MANTISSA_SIZE), rm, flags);
    }

    public long floatToDouble(final int a, @SuppressWarnings("unused") final int rm) {
        final int sign = SoftFloat.getSign(a);
        int exponent = SoftFloat.getExponent(a);
        int mantissa = SoftFloat.getMantissa(a);

        if (exponent == SoftFloat.EXPONENT_MASK) {
            if (mantissa != 0) { // NaN
                if (SoftFloat.isSignalingNaN(a)) {
                    flags.raise(FLAG_INVALID);
                }
                return nan();
            } else { // Infinity
                return pack(sign, EXPONENT_MASK, 0);
            }
        }

        if (exponent == 0) {
            if (mantissa == 0) { // zero
                return pack(sign, 0, 0);
            } else { // subnormal
                final int shift = SoftFloat.subnormalShift(mantissa);
                exponent = 1 - shift;
                mantissa <<= shift;
            }
        }

        return pack(sign,
                // make exponent relative to new bias
                exponent + (BIAS - SoftFloat.BIAS),
                // left align to implicit leading bit
                (long) mantissa << (MANTISSA_SIZE - SoftFloat.MANTISSA_SIZE)
        );
    }

    private long longToDouble(final long a, final int rm, final boolean isUnsigned) {
        final int sign;
        long mantissa;
        if (!isUnsigned && a < 0) {
            sign = 1;
            mantissa = -a;
        } else {
            sign = 0;
            mantissa = a;
        }

        int exponent = BIAS + SIZE - 2;
        final int l = Long.SIZE - Long.numberOfLeadingZeros(mantissa) - (SIZE - 1);
        if (l > 0) {
            final long mask = (1L << l) - 1;
            mantissa = (mantissa >>> l) | ((mantissa & mask) != 0 ? 1 : 0);
            exponent += l;
        }
        return normalize(sign, exponent, mantissa, rm, flags);
    }

    private long doubleToLong(final long a, final int rm, final int intSize, final boolean isUnsigned) {
        int sign = getSign(a);
        int exponent = getExponent(a);
        long mantissa = getMantissa(a);

        if (exponent == EXPONENT_MASK && mantissa != 0) { // NaN
            sign = 0; // Treat as positive infinity.
        }

        if (exponent == 0) { // Zero or subnormal
            exponent = 1;
        } else { // normal, make implicit leading 1 explicit
            mantissa |= MANTISSA_IMPLICIT_BIT;
        }

        mantissa = mantissa << RND_SIZE;
        exponent = exponent - BIAS - MANTISSA_SIZE;

        final long max;
        if (isUnsigned) {
            max = ((long) sign - 1) >>> (Long.SIZE - intSize);
        } else {
            max = (1L << (intSize - 1)) - (sign ^ 1);
        }

        long result;
        if (exponent >= 0) {
            if (exponent <= (intSize - 1 - MANTISSA_SIZE)) {
                result = (mantissa >>> RND_SIZE) << exponent;
                if (Long.compareUnsigned(result, max) > 0) { // overflow
                    flags.raise(FLAG_INVALID);
                    return max;
                }
            } else { // overflow
                flags.raise(FLAG_INVALID);
                return max;
            }
        } else {
            mantissa = shiftRightAndJam(mantissa, -exponent);

            final int addend;
            switch (rm) {
                case RM_RNE, RM_RMM -> addend = 1 << (RND_SIZE - 1);
                case RM_RTZ -> addend = 0;
                case RM_RDN, RM_RUP -> {
                    if (sign == 0 ? (rm == RM_RUP) : (rm == RM_RDN)) {
                        addend = (1 << RND_SIZE) - 1;
                    } else {
                        addend = 0;
                    }
                }
                default -> throw new IllegalArgumentException();
            }

            final long rnd_bits = mantissa & ((1 << RND_SIZE) - 1);
            mantissa = (mantissa + addend) >>> RND_SIZE;
            if (rm == RM_RNE && rnd_bits == (1 << (RND_SIZE - 1))) {
                mantissa &= ~1;
            }

            if (Long.compareUnsigned(mantissa, max) > 0) { // overflow
                flags.raise(FLAG_INVALID);
                return max;
            }

            result = mantissa;
            if (rnd_bits != 0) {
                flags.raise(FLAG_INEXACT);
            }
        }

        if (sign != 0) {
            result = -result;
        }

        return result;
    }

    private static long unsignedMultiplyHigh(final long a, final long b) {
        return Math.multiplyHigh(a, b) + ((a >> 63) & b) + ((b >> 63) & a);
    }

    private static long divideUnsigned128(final long dividendHigh, long divisor) {
        final int shift = Long.numberOfLeadingZeros(divisor);
        divisor <<= shift;
        final long vn1 = divisor >>> 32;
        final long vn0 = divisor & 0xFFFFFFFFL;
        final long un64 = dividendHigh << shift;

        long q1 = Long.divideUnsigned(un64, vn1);
        long rhat = un64 - q1 * vn1;
        while (q1 > 0xFFFFFFFFL || Long.compareUnsigned(q1 * vn0, rhat << 32) > 0) {
            q1--;
            rhat += vn1;
            if (rhat > 0xFFFFFFFFL) {
                break;
            }
        }

        final long un21 = (un64 << 32) - q1 * divisor;
        long q0 = Long.divideUnsigned(un21, vn1);
        rhat = un21 - q0 * vn1;
        while (q0 > 0xFFFFFFFFL || Long.compareUnsigned(q0 * vn0, rhat << 32) > 0) {
            q0--;
            rhat += vn1;
            if (rhat > 0xFFFFFFFFL) {
                break;
            }
        }

        return (q1 << 32) | q0;
    }

    private static long sqrtAndJam(final long value) {
        if (value == 0) {
            return 0;
        }

        long s = (long) (Math.sqrt((double) value) * 0x1p32 + 4096.0);
        long u = average(divideUnsigned128(value, s), s);
        while (Long.compareUnsigned(u, s) < 0) {
            s = u;
            u = average(divideUnsigned128(value, s), s);
        }

        final long jam = (unsignedMultiplyHigh(s, s) != value || s * s != 0) ? 1 : 0;
        return s | jam;
    }

    private static long average(final long a, final long b) {
        return (a >>> 1) + (b >>> 1) + (a & b & 1);
    }

    private long handleMinMaxNaN(final long a, final long b) {
        if (isSignalingNaN(a) || isSignalingNaN(b)) {
            flags.raise(FLAG_INVALID);
        }
        // NB: For non-RISC-V we'd return NaN here. However, as the primary use-case
        //     of this is the RISC-V emulator, we stay true to the spec here, VIp68:
        //     "If both inputs are NaNs, the result is the canonical NaN. If only one operand
        //      is a NaN, the result is the non-NaN operand. Signaling NaN inputs set the
        //      invalid operation exception flag, even when the result is not NaN."
        //     Where the "canonical NaN" is the quiet NaN.
        if (isNaN(a)) {
            if (isNaN(b)) {
                return nan();
            } else {
                return b;
            }
        } else {
            return a;
        }
    }

    private static boolean isSignalingNaN(final long a) {
        return isNaN(a) && (a & QUIET_NAN_MASK) == 0;
    }

    private static int subnormalShift(final long mantissa) {
        return MANTISSA_SIZE - (SIZE - 1 - Long.numberOfLeadingZeros(mantissa));
    }

    private static long normalize(final int sign, final int exponent, final long mantissa, final int rm, final SoftFloat.Flags flags) {
        final int shift = Long.numberOfLeadingZeros(mantissa) - (SIZE - 1 - INTERNAL_MANTISSA_SIZE);
        assert shift >= 0;
        return round(sign, exponent - shift, mantissa << shift, rm, flags);
    }

    private static long normalize(final int sign, final int exponent, final long mantissa0, final long mantissa1, final int rm, final SoftFloat.Flags flags) {
        final int l;
        if (mantissa1 == 0) {
            l = SIZE + Long.numberOfLeadingZeros(mantissa0);
        } else {
            l = Long.numberOfLeadingZeros(mantissa1);
        }

        final int shift = l - (SIZE - 1 - INTERNAL_MANTISSA_SIZE);
        assert shift >= 0;

        final long mantissa;
        if (shift == 0) {
            mantissa = mantissa1 | (mantissa0 != 0 ? 1 : 0);
        } else if (shift < SIZE) {
            mantissa = (mantissa1 << shift)
                    | (mantissa0 >>> (SIZE - shift))
                    | ((mantissa0 << shift) != 0 ? 1 : 0);
        } else {
            mantissa = mantissa0 << (shift - SIZE);
        }

        return round(sign, exponent - shift, mantissa, rm, flags);
    }

    private static long round(final int sign, int exponent, long mantissa, final int rm, final SoftFloat.Flags flags) {
        final int addend;
        switch (rm) {
            case RM_RNE, RM_RMM -> addend = 1 << (RND_SIZE - 1);
            case RM_RTZ -> addend = 0;
            case RM_RDN, RM_RUP -> {
                if (sign == 0 ? (rm == RM_RUP) : (rm == RM_RDN)) {
                    addend = (1 << RND_SIZE) - 1;
                } else {
                    addend = 0;
                }
            }
            default -> throw new IllegalArgumentException();
        }

        final int rnd_bits;
        if (exponent <= 0) {
            final long min = 1L << (SIZE - 1);
            final boolean isSubnormal = exponent < 0 || Long.compareUnsigned(mantissa + addend, min) < 0;
            final int diff = 1 - exponent;
            mantissa = shiftRightAndJam(mantissa, diff);
            rnd_bits = (int) (mantissa & ((1 << RND_SIZE) - 1));
            if (isSubnormal && rnd_bits != 0) {
                flags.raise(FLAG_UNDERFLOW);
            }
            exponent = 1;
        } else {
            rnd_bits = (int) (mantissa & ((1 << RND_SIZE) - 1));
        }

        if (rnd_bits != 0) {
            flags.raise(FLAG_INEXACT);
        }

        mantissa = (mantissa + addend) >>> RND_SIZE;
        if (rm == RM_RNE && rnd_bits == (1 << (RND_SIZE - 1))) {
            mantissa &= ~1;
        }
        exponent += mantissa >>> (MANTISSA_SIZE + 1);
        if (mantissa <= MANTISSA_MASK) {
            exponent = 0;
        } else if (exponent >= EXPONENT_MASK) {
            if (addend == 0) {
                exponent = EXPONENT_MASK - 1;
                mantissa = MANTISSA_MASK;
            } else {
                exponent = EXPONENT_MASK;
                mantissa = 0;
            }
            flags.raise(FLAG_OVERFLOW | FLAG_INEXACT);
        }
        return pack(sign, exponent, mantissa);
    }

    private static long shiftRightAndJam(final long a, final int d) {
        if (d == 0) {
            return a;
        }
        if (d >= SIZE) {
            return a != 0 ? 1 : 0;
        }
        return (a >>> d) | ((a & ((1L << d) - 1)) != 0 ? 1 : 0);
    }

    private static long pack(final int sign, final int exponent, final long mantissa) {
        return (long) sign << (SIZE - 1) | (Integer.toUnsignedLong(exponent) << MANTISSA_SIZE) | (mantissa & MANTISSA_MASK);
    }

    private static int getSign(final long a) {
        return (int) (a >>> (EXPONENT_SIZE + MANTISSA_SIZE));
    }

    private static int getExponent(final long a) {
        return (int) ((a >>> MANTISSA_SIZE) & EXPONENT_MASK);
    }

    private static long getMantissa(final long a) {
        return a & MANTISSA_MASK;
    }

}
