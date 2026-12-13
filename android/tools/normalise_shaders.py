#!/usr/bin/env python3
"""Make the original Sonic 2 HD desktop GLSL shaders valid GLSL ES 3.00.

The shaders shipped with the PC release are written for desktop GLSL 330,
which implicitly converts int literals to float. OpenGL ES 3.00 drivers
(notably ARM Mali and ANGLE) reject several of those conversions, e.g.

    float lightness = 0;            // int -> float initializer
    vec4(colour.rgb, 0)             // int in a float constructor
    d / (2 - rgb_max - rgb_min)     // int literal in float arithmetic
    uniform float weight[5] = ...;  // initializers are illegal on uniforms

Only integer literals are rewritten to their float equivalent (0 -> 0.0),
which is value-preserving: no visual change, no shader logic change.

Usage: normalise_shaders.py [--check] [--quiet] <file-or-dir> [...]
"""
import os
import re
import sys

INT_LITERAL = re.compile(r"(?<![\w.])(-?\d+)(?![\w.])")
FLOAT_CONSTRUCTOR = re.compile(r"\b(vec[234]|mat[234])\s*\(([^()]*)\)")
FLOAT_INIT = re.compile(r"\bfloat\s+(\w+)\s*=\s*(-?\d+)\s*;")
UNIFORM_INIT = re.compile(r"(?m)^(\s*uniform\b[^;=]*?)\s*=[^;]*;")
DECL = re.compile(r"\b(float|vec[234]|mat[234]|int|uint|bool|ivec[234]|uvec[234]|bvec[234])\s+([A-Za-z_]\w*)")
MEMBER_ASSIGN = re.compile(r"\b([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+)\s*=\s*(-?\d+)\s*;")

# Builtins that always return a float when called.
FLOAT_BUILTINS = {
    "length", "distance", "dot", "normalize", "cross",
    "texture", "texture2D", "textureCube", "textureLod", "textureGrad",
    "pow", "exp", "log", "exp2", "log2", "sqrt", "inversesqrt",
    "sin", "cos", "tan", "asin", "acos", "atan",
    "radians", "degrees", "fract", "floor", "ceil",
}

# Builtins that take float arguments (int literals inside such a call are
# rewritten when another argument is already a float).
FLOAT_FUNCS = {
    "clamp", "min", "max", "mix", "step", "smoothstep", "pow", "mod", "atan",
    "abs", "sign", "floor", "ceil", "fract", "sqrt", "inversesqrt", "exp",
    "log", "exp2", "log2", "sin", "cos", "tan", "asin", "acos", "radians",
    "degrees", "length", "distance", "dot", "normalize", "reflect",
    "refract", "faceforward",
}
CALL_HEAD = re.compile(r"\b(" + "|".join(sorted(FLOAT_FUNCS)) + r")\s*\(")

TOKEN_RE = re.compile(
    r"""
      (?P<ws>\s+)
    | (?P<lcomment>//[^\n]*)
    | (?P<bcomment>/\*.*?\*/)
    | (?P<number>\d+\.\d*(?:[eE][-+]?\d+)?|\.\d+(?:[eE][-+]?\d+)?|\d+(?:[eE][-+]?\d+)?)
    | (?P<ident>[A-Za-z_]\w*)
    | (?P<op><<=|>>=|\+\+|--|<<|>>|<=|>=|==|!=|&&|\|\||\+=|-=|\*=|/=|[-+*/%<>=!&|^~?:])
    | (?P<punct>[(){}\[\],;.])
    """,
    re.VERBOSE | re.DOTALL,
)


def tokenize(text):
    tokens = []
    pos = 0
    while pos < len(text):
        m = TOKEN_RE.match(text, pos)
        if not m:
            pos += 1
            continue
        kind = m.lastgroup
        if kind not in ("ws", "lcomment", "bcomment"):
            tokens.append((kind, m.group(), m.start(), m.end()))
        pos = m.end()
    return tokens


def is_int_literal(tok):
    return tok[0] == "number" and re.fullmatch(r"\d+", tok[1]) is not None


def is_float_literal(tok):
    return tok[0] == "number" and re.fullmatch(r"\d+", tok[1]) is None


def matching_open(tokens, close_idx):
    """Index of the '(' matching tokens[close_idx] == ')'."""
    depth = 0
    for i in range(close_idx, -1, -1):
        if tokens[i][1] == ")":
            depth += 1
        elif tokens[i][1] == "(":
            depth -= 1
            if depth == 0:
                return i
    return None


def comment_mask(text):
    """True for characters that belong to a // or /* */ comment."""
    mask = [False] * len(text)
    for m in re.finditer(r"//[^\n]*|/\*.*?\*/", text, re.DOTALL):
        for i in range(m.start(), m.end()):
            mask[i] = True
    return mask


def args_have_float(args, decls):
    if re.search(r"\d+\.\d|\d+\.(?!\d)", args):
        return True
    for m in re.finditer(r"[A-Za-z_]\w*", args):
        if any(dname == m.group() and dfloat for _, dname, dfloat in decls):
            return True
        if m.group() in FLOAT_BUILTINS:
            return True
    return False


def name_is_float(name, pos, decls):
    """Type of `name` at `pos`: nearest preceding declaration wins."""
    best = None
    for dpos, dname, dfloat in decls:
        if dname == name and dpos <= pos and (best is None or dpos > best[0]):
            best = (dpos, dfloat)
    return best[1] if best else False


def group_is_float(tokens, open_idx, close_idx, decls):
    for i in range(open_idx + 1, close_idx):
        kind, text = tokens[i][0], tokens[i][1]
        if is_float_literal(tokens[i]):
            return True
        if kind == "ident" and name_is_float(text, tokens[i][2], decls):
            return True
        if kind == "ident" and text in FLOAT_BUILTINS and i + 1 < len(tokens) and tokens[i + 1][1] == "(":
            return True
    return False


def operand_is_float(tokens, idx, decls):
    """True if the operand ending at tokens[idx] is a float expression."""
    if idx < 0:
        return False
    kind, text = tokens[idx][0], tokens[idx][1]
    if kind == "number":
        return is_float_literal(tokens[idx])
    if kind == "ident":
        base = text
        # member access: base.field
        j = idx - 1
        while j >= 1 and tokens[j][1] == "." and tokens[j - 1][0] == "ident":
            base = tokens[j - 1][1]
            j -= 2
        if name_is_float(base, tokens[idx][2], decls):
            return True
        if base in FLOAT_BUILTINS and idx + 1 < len(tokens) and tokens[idx + 1][1] == "(":
            return True
        return False
    if text == ")":
        open_idx = matching_open(tokens, idx)
        return open_idx is not None and group_is_float(tokens, open_idx, idx, decls)
    return False


def operand_starts_float(tokens, idx, decls):
    """True if the operand starting at tokens[idx] is a float expression."""
    if idx >= len(tokens):
        return False
    kind, text = tokens[idx][0], tokens[idx][1]
    if kind == "number":
        return is_float_literal(tokens[idx])
    if kind == "ident":
        if name_is_float(text, tokens[idx][2], decls):
            return True
        if text in FLOAT_BUILTINS and idx + 1 < len(tokens) and tokens[idx + 1][1] == "(":
            return True
        return False
    if text == "(":
        depth = 0
        for j in range(idx, len(tokens)):
            if tokens[j][1] == "(":
                depth += 1
            elif tokens[j][1] == ")":
                depth -= 1
                if depth == 0:
                    return group_is_float(tokens, idx, j, decls)
    return False


BINARY_OPS = {"-", "*", "/", "+", "<", ">", "<=", ">=", "==", "!="}


def is_binary_op(tokens, idx):
    if tokens[idx][1] not in BINARY_OPS:
        return False
    if idx == 0:
        return False
    prev = tokens[idx - 1][1]
    return prev not in ("(", ",", "=", "[", "{", ";", ":")


def fix_float_calls(text, decls):
    """clamp(x, 0, 1) -> clamp(x, 0.0, 1.0) when an argument is float."""
    for _ in range(8):
        replacements = []
        mask = comment_mask(text)
        for m in CALL_HEAD.finditer(text):
            if mask[m.start()]:
                continue
            # Never scan into #define bodies: macros may contain unbalanced
            # parentheses and are expanded by the driver's preprocessor.
            line_start = text.rfind("\n", 0, m.start()) + 1
            if text[line_start:m.start()].lstrip().startswith("#"):
                continue
            start = m.end()
            depth = 1
            j = start
            while j < len(text) and depth:
                if mask[j]:
                    j += 1
                    continue
                if text[j] == "(":
                    depth += 1
                elif text[j] == ")":
                    depth -= 1
                j += 1
            if depth:
                continue
            args = text[start:j - 1]
            if not args_have_float(args, decls):
                continue
            new_args = INT_LITERAL.sub(lambda n: n.group(1) + ".0", args)
            if new_args != args:
                replacements.append((start, j - 1, new_args))
        if not replacements:
            break
        for start, end, new in reversed(replacements):
            text = text[:start] + new + text[end:]
    return text


def fix_mixed_arithmetic(text, decls):
    tokens = tokenize(text)
    replacements = []
    for i, tok in enumerate(tokens):
        if not is_int_literal(tok):
            continue
        literal = tok[1]
        # literal op <float>
        if i + 2 < len(tokens) and is_binary_op(tokens, i + 1) and operand_starts_float(tokens, i + 2, decls):
            replacements.append((tok[2], tok[3], literal + ".0"))
            continue
        # <float> op literal
        if i >= 2 and is_binary_op(tokens, i - 1) and operand_is_float(tokens, i - 2, decls):
            replacements.append((tok[2], tok[3], literal + ".0"))
    for start, end, new in reversed(replacements):
        text = text[:start] + new + text[end:]
    return text


def normalise(text):
    decls = [(m.start(), m.group(2), m.group(1) in
              ("float", "vec2", "vec3", "vec4", "mat2", "mat3", "mat4"))
             for m in DECL.finditer(text)]

    # Uniform initializers are illegal in GLSL ES (the engine sets them).
    text = UNIFORM_INIT.sub(r"\1;", text)

    # float x = <int>;
    text = FLOAT_INIT.sub(lambda m: f"float {m.group(1)} = {m.group(2)}.0;", text)

    # int literals inside float vector/matrix constructors (also nested)
    for _ in range(8):
        changed = False

        def constructor(m):
            nonlocal changed
            args = INT_LITERAL.sub(lambda n: n.group(1) + ".0", m.group(2))
            if args != m.group(2):
                changed = True
            return f"{m.group(1)}({args})"

        text = FLOAT_CONSTRUCTOR.sub(constructor, text)
        if not changed:
            break

    # int literal in arithmetic/comparison with a float operand (repeat:
    # converting one literal can make its neighbour's operand float)
    for _ in range(8):
        fixed = fix_mixed_arithmetic(text, decls)
        if fixed == text:
            break
        text = fixed

    # int literals in float builtin calls: clamp(x, 0, 1) -> clamp(x, 0.0, 1.0)
    text = fix_float_calls(text, decls)

    # float member assignment from an int literal: texel.x = 0;
    mask = comment_mask(text)

    def member_assign(m):
        base = m.group(1).split(".")[0]
        if not mask[m.start()] and name_is_float(base, m.start(), decls):
            return f"{m.group(1)} = {m.group(2)}.0;"
        return m.group(0)

    text = MEMBER_ASSIGN.sub(member_assign, text)
    return text


def main(argv):
    check = False
    quiet = False
    paths = []
    for a in argv:
        if a == "--check":
            check = True
        elif a == "--quiet":
            quiet = True
        elif a in ("-h", "--help"):
            print(__doc__)
            return 0
        elif a.startswith("-"):
            print(f"Unknown option: {a}", file=sys.stderr)
            return 2
        else:
            paths.append(a)
    if not paths:
        print(__doc__, file=sys.stderr)
        return 2

    files = []
    for p in paths:
        if os.path.isdir(p):
            for root, _dirs, names in os.walk(p):
                files.extend(os.path.join(root, n) for n in sorted(names) if n.endswith(".shader"))
        else:
            files.append(p)

    changed_count = 0
    for path in files:
        with open(path, encoding="utf-8-sig", newline="") as fh:
            original = fh.read()
        fixed = normalise(original)
        if fixed == original:
            continue
        changed_count += 1
        if check:
            print(f"would normalise: {path}")
        else:
            with open(path, "w", encoding="utf-8", newline="") as fh:
                fh.write(fixed)
            if not quiet:
                print(f"normalised: {path}")
    if check and changed_count:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
