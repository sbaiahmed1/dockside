import { describe, expect, it } from "vitest";
import { sameText } from "../src/testing";

describe("the text of an element in a flow", () => {
  it("is all of it, in any case, as it is or as a regular expression", () => {
    expect(sameText("save")("SAVE ")).toBe(true);
    expect(sameText("Save")("Save all")).toBe(false);
    expect(sameText("Save.*")("Save\nall")).toBe(true);
    expect(sameText("Total (2)")("total (2)")).toBe(true);
    expect(sameText("Total (2")("Total (2")).toBe(true);
    expect(sameText("a|b")("ab")).toBe(false);
    expect(sameText("p.a", "p\\.a")("pXa")).toBe(false);
    expect(sameText("p.a", "p\\.a")("P.A")).toBe(true);
    expect(sameText(".*")(undefined)).toBe(false);
  });
});
