package com.e2eq.framework.model.security;

import com.e2eq.framework.util.IOCase;
import com.e2eq.framework.util.WildCardMatcher;
import java.util.*;

/** Language inclusion for the case-insensitive '*' and '?' SecurityURI glob syntax (not regex). */
final class WildcardSubsumption {
    private WildcardSubsumption() {}
    private record Pair(BitSet narrow, BitSet broad) {}

    static boolean includes(String broad, String narrow) {
        if (broad == null || narrow == null) return Objects.equals(broad, narrow);
        broad = foldCase(broad);
        narrow = foldCase(narrow);
        if (broad.equals(narrow) || broad.equals("*")) return true;
        if (narrow.indexOf('*') < 0 && narrow.indexOf('?') < 0)
            return WildCardMatcher.wildcardMatch(narrow, broad, IOCase.INSENSITIVE);
        // WildCardMatcher clears anyChars when it consumes '?', so a preceding
        // star consumes nothing. Normalize that behavior before language inclusion.
        broad = matcherPattern(broad);
        narrow = matcherPattern(narrow);
        Set<Character> alphabet = new HashSet<>();
        for (char c : (broad + narrow).toCharArray()) if (c != '*' && c != '?') alphabet.add(c);
        char other = 0;
        while (alphabet.contains(other)) other++;
        alphabet.add(other); // all characters absent from the patterns form one equivalence class
        Queue<Pair> pending = new ArrayDeque<>();
        Set<Pair> seen = new HashSet<>();
        pending.add(new Pair(start(narrow), start(broad)));
        while (!pending.isEmpty()) {
            Pair p = pending.remove();
            if (!seen.add(p)) continue;
            if (p.narrow().get(narrow.length()) && !p.broad().get(broad.length())) return false;
            for (char c : alphabet) {
                BitSet next = step(narrow, p.narrow(), c);
                if (!next.isEmpty()) pending.add(new Pair(next, step(broad, p.broad(), c)));
            }
        }
        return true;
    }
    private static String foldCase(String value) {
        StringBuilder folded = new StringBuilder(value.length());
        for (char c : value.toCharArray()) folded.append(Character.toLowerCase(Character.toUpperCase(c)));
        return folded.toString();
    }
    private static String matcherPattern(String pattern) {
        StringBuilder out = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*' && out.length() > 0 && out.charAt(out.length() - 1) == '*') continue;
            if (c == '?' && out.length() > 0 && out.charAt(out.length() - 1) == '*')
                out.setLength(out.length() - 1);
            out.append(c);
        }
        return out.toString();
    }
    private static BitSet start(String pattern) {
        BitSet s = new BitSet(); s.set(0); return closure(pattern, s);
    }
    private static BitSet closure(String pattern, BitSet s) {
        for (int i = s.nextSetBit(0); i >= 0 && i < pattern.length(); i = s.nextSetBit(i + 1))
            if (pattern.charAt(i) == '*') s.set(i + 1);
        return s;
    }
    private static BitSet step(String pattern, BitSet states, char c) {
        BitSet next = new BitSet();
        for (int i = states.nextSetBit(0); i >= 0 && i < pattern.length(); i = states.nextSetBit(i + 1)) {
            char token = pattern.charAt(i);
            if (token == '*') next.set(i);
            else if (token == '?' || token == c) next.set(i + 1);
        }
        return closure(pattern, next);
    }
}
