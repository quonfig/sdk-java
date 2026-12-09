package com.quonfig.sdk.eval;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** A single condition inside a {@link Rule}. */
public final class Criterion {
  private final String propertyName;
  private final String operator;
  private final Value valueToMatch;

  // Derived once, when the criterion is built at install, instead of on every evaluation
  // (qfg-hcu43.5). Package-private: read by Evaluator and Operators only.

  /** {@code propertyName} split at the first dot, as {@link ContextSet#getContextValue} does. */
  final String contextName;

  final String contextKey;

  /** {@code propertyName} is one of the {@code *.current-time} properties. */
  final boolean currentTime;

  /**
   * What {@link Operators#evaluateCriterion} would derive from {@code valueToMatch} on every call
   * for this operator (the match-string list, the compiled pattern, the parsed date, ...), or
   * {@link #NOT_DERIVED} when it was not derived here; then the operator computes it per call, as
   * it always did. Never throws: a value that fails to derive is left {@link #NOT_DERIVED}.
   */
  final Object matchData;

  static final Object NOT_DERIVED = new Object();

  /** {@link #matchData} of a PROP_MATCHES / PROP_DOES_NOT_MATCH pattern that does not compile. */
  static final Object INVALID_PATTERN = new Object();

  public Criterion(String propertyName, String operator, Value valueToMatch) {
    this(propertyName, operator, valueToMatch, true);
  }

  /** Test seam: {@code derive} false leaves {@link #matchData} {@link #NOT_DERIVED}. */
  Criterion(String propertyName, String operator, Value valueToMatch, boolean derive) {
    this.propertyName = propertyName;
    this.operator = Objects.requireNonNull(operator, "operator");
    this.valueToMatch = valueToMatch;

    this.currentTime = ContextSet.isCurrentTimeProperty(propertyName);
    int dot = propertyName == null ? -1 : propertyName.indexOf('.');
    if (propertyName == null) {
      this.contextName = null;
      this.contextKey = null;
    } else if (dot < 0) {
      this.contextName = "";
      this.contextKey = propertyName;
    } else {
      this.contextName = propertyName.substring(0, dot);
      this.contextKey = propertyName.substring(dot + 1);
    }
    Object derived = NOT_DERIVED;
    if (derive) {
      try {
        derived = derive(operator, valueToMatch);
      } catch (RuntimeException e) {
        derived = NOT_DERIVED;
      }
    }
    this.matchData = derived;
  }

  private static Object derive(String op, Value matchValue) {
    if (matchValue == null) return NOT_DERIVED;
    Object raw = matchValue.value();
    switch (op) {
      case Operators.PROP_IS_ONE_OF:
      case Operators.PROP_IS_NOT_ONE_OF:
      case Operators.PROP_STARTS_WITH_ONE_OF:
      case Operators.PROP_DOES_NOT_START_WITH_ONE_OF:
      case Operators.PROP_ENDS_WITH_ONE_OF:
      case Operators.PROP_DOES_NOT_END_WITH_ONE_OF:
      case Operators.PROP_CONTAINS_ONE_OF:
      case Operators.PROP_DOES_NOT_CONTAIN_ONE_OF:
        {
          List<String> strings = Operators.stringListOf(matchValue);
          return strings == null ? null : Collections.unmodifiableList(strings);
        }
      case Operators.PROP_MATCHES:
      case Operators.PROP_DOES_NOT_MATCH:
        if (!(raw instanceof String)) return NOT_DERIVED;
        try {
          return Pattern.compile((String) raw);
        } catch (PatternSyntaxException e) {
          return INVALID_PATTERN;
        }
      case Operators.IN_INT_RANGE:
        return Operators.extractIntRange(matchValue);
      case Operators.PROP_GREATER_THAN:
      case Operators.PROP_GREATER_THAN_OR_EQUAL:
      case Operators.PROP_LESS_THAN:
      case Operators.PROP_LESS_THAN_OR_EQUAL:
        return Operators.isNumber(raw) ? Operators.toDouble(raw) : NOT_DERIVED;
      case Operators.PROP_BEFORE:
      case Operators.PROP_AFTER:
        return Operators.dateToMillis(raw);
      case Operators.PROP_SEMVER_LESS_THAN:
      case Operators.PROP_SEMVER_EQUAL:
      case Operators.PROP_SEMVER_GREATER_THAN:
        return raw instanceof String ? SemanticVersion.parseQuietly((String) raw) : NOT_DERIVED;
      case Operators.IN_SEG:
      case Operators.NOT_IN_SEG:
        return Operators.toStringOrEmpty(raw);
      default:
        return NOT_DERIVED;
    }
  }

  public String propertyName() {
    return propertyName;
  }

  public String operator() {
    return operator;
  }

  public Value valueToMatch() {
    return valueToMatch;
  }
}
