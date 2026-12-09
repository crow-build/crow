//! Damerau–Levenshtein fuzzy matcher for CLI "did you mean" suggestions (`docs/proposal/CLI.md`).

/// Computes the Optimal String Alignment (restricted Damerau–Levenshtein) edit distance between
/// `a` and `b`, counting insertions, deletions, substitutions, and adjacent transpositions as 1.
pub fn damerau_levenshtein(a: &str, b: &str) -> usize {
    let a_chars: Vec<char> = a.chars().collect();
    let b_chars: Vec<char> = b.chars().collect();
    let m = a_chars.len();
    let n = b_chars.len();
    if m == 0 {
        return n;
    }
    if n == 0 {
        return m;
    }

    let mut dp = vec![vec![0usize; n + 1]; m + 1];
    for (i, row) in dp.iter_mut().enumerate() {
        row[0] = i;
    }
    for j in 0..=n {
        dp[0][j] = j;
    }

    for i in 1..=m {
        for j in 1..=n {
            let cost = usize::from(a_chars[i - 1] != b_chars[j - 1]);
            let del = dp[i - 1][j] + 1;
            let ins = dp[i][j - 1] + 1;
            let sub = dp[i - 1][j - 1] + cost;
            let mut best = del.min(ins).min(sub);
            if i > 1
                && j > 1
                && a_chars[i - 1] == b_chars[j - 2]
                && a_chars[i - 2] == b_chars[j - 1]
            {
                best = best.min(dp[i - 2][j - 2] + 1);
            }
            dp[i][j] = best;
        }
    }

    dp[m][n]
}

/// Returns the closest candidate within `max_distance` (case-insensitive), or `None`.
///
/// A candidate that starts with the input wins over a closer one that doesn't (`stat` suggests
/// `status`, not `start`): an unfinished word is a likelier mistake than a typo. Otherwise ties
/// break by spec order (first candidate wins). Very short inputs require the edit distance to be
/// strictly less than the longer string's length so single-character typos don't match unrelated
/// words.
pub fn suggest<'a>(input: &str, candidates: &[&'a str], max_distance: usize) -> Option<&'a str> {
    if input.is_empty() || candidates.is_empty() {
        return None;
    }
    let needle = input.to_ascii_lowercase();
    let needle_len = needle.chars().count();
    // (is not a prefix match, distance): lower is better.
    let mut best: Option<((bool, usize), &'a str)> = None;

    for &cand in candidates {
        if cand.is_empty() {
            continue;
        }
        let hay = cand.to_ascii_lowercase();
        let hay_len = hay.chars().count();
        let dist = damerau_levenshtein(&needle, &hay);
        if dist == 0 || dist > max_distance {
            continue;
        }
        if dist >= needle_len.max(hay_len) {
            continue;
        }
        let rank = (!hay.starts_with(&needle), dist);
        match best {
            Some((best_rank, _)) if rank >= best_rank => {}
            _ => best = Some((rank, cand)),
        }
    }

    best.map(|(_, c)| c)
}

/// Convenience wrapper with the default threshold (`<= 2`) from `docs/proposal/CLI.md`.
pub fn suggest_default<'a>(input: &str, candidates: &[&'a str]) -> Option<&'a str> {
    suggest(input, candidates, 2)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn damerau_levenshtein_counts_transpositions_as_one() {
        assert_eq!(damerau_levenshtein("build", "build"), 0);
        assert_eq!(damerau_levenshtein("buidl", "build"), 1);
        assert_eq!(damerau_levenshtein("--desing-system", "--design-system"), 1);
        assert_eq!(damerau_levenshtein("--releas", "--release"), 1);
        assert_eq!(damerau_levenshtein("stat", "status"), 2);
        assert_eq!(damerau_levenshtein("materail3", "material3"), 1);
        assert_eq!(damerau_levenshtein("", "abc"), 3);
    }

    #[test]
    fn suggests_closest_candidate_within_distance_two() {
        let cmds = [
            "new", "dev", "run", "add", "build", "test", "format", "doctor", "daemon",
        ];
        assert_eq!(suggest_default("buidl", &cmds), Some("build"));
        assert_eq!(suggest_default("doctro", &cmds), Some("doctor"));
        assert_eq!(suggest_default("fromat", &cmds), Some("format"));
        assert_eq!(suggest_default("completely-unrelated", &cmds), None);
        assert_eq!(suggest_default("z", &cmds), None);
    }

    #[test]
    fn an_unfinished_word_beats_a_closer_typo() {
        let sub = ["start", "stop", "status"];
        assert_eq!(suggest_default("stat", &sub), Some("status"));
        assert_eq!(suggest_default("stra", &sub), Some("start"));
    }
}
