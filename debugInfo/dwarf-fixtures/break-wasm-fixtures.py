"""Writes the modules of test-data/wasm32/broken from the intact fixtures. Called by build-wasm-fixtures.sh.

Every change replaces bytes in place and checks the old value first, so a fixture with another layout stops the script.
"""

import sys
from pathlib import Path

UINT_FORMS = {0x0B: 1, 0x05: 2, 0x06: 4, 0x07: 8, 0x0C: 1, 0x17: 4, 0x0E: 4, 0x1F: 4, 0x01: 4,
              0x25: 1, 0x26: 2, 0x27: 3, 0x28: 4, 0x29: 1, 0x2A: 2, 0x2B: 3, 0x2C: 4}
ULEB_FORMS = {0x0F, 0x1A, 0x1B, 0x22, 0x23}

DW_AT_RANGES = 0x55
DW_AT_STR_OFFSETS_BASE = 0x72
DW_TAG_ENUMERATOR = 0x28


def uleb(data, at):
    value = shift = 0
    while True:
        byte = data[at]
        at += 1
        value |= (byte & 0x7F) << shift
        shift += 7
        if byte < 0x80:
            return value, at


class Module:
    def __init__(self, path):
        self.data = bytearray(path.read_bytes())
        assert self.data[:4] == b"\0asm", path
        self.sections = {}
        at = 8
        while at < len(self.data):
            kind = self.data[at]
            size, start = uleb(self.data, at + 1)
            if kind == 0:
                length, name_at = uleb(self.data, start)
                name = self.data[name_at:name_at + length].decode()
                self.sections[name] = (name_at + length, start + size)
            at = start + size

    def u32(self, at):
        return int.from_bytes(self.data[at:at + 4], "little")

    def replace(self, at, old, new, size):
        found = int.from_bytes(self.data[at:at + size], "little")
        assert found == old, f"expected {old:#x} at {at:#x}, found {found:#x}"
        self.data[at:at + size] = new.to_bytes(size, "little")

    def units(self, section):
        """Positions of the length fields."""
        at, end = self.sections[section]
        result = []
        while at < end:
            result.append(at)
            at += 4 + self.u32(at)
        assert at == end, section
        return result

    def abbreviations(self, unit):
        """(code, tag, position of the tag, [(attribute, form, position of the form)]) of the table of a unit."""
        at = self.sections[".debug_abbrev"][0] + self.u32(unit + 8)
        result = []
        while True:
            code, at = uleb(self.data, at)
            if code == 0:
                return result
            tag_at = at
            tag, at = uleb(self.data, at)
            at += 1
            attributes = []
            while True:
                name, at = uleb(self.data, at)
                form_at = at
                form, at = uleb(self.data, at)
                if form == 0x21:
                    while self.data[at] >= 0x80:
                        at += 1
                    at += 1
                if name == 0 and form == 0:
                    break
                attributes.append((name, form, form_at))
            result.append((code, tag, tag_at, attributes))

    def root_value(self, unit, wanted):
        """Position of the value of an attribute of the root DIE."""
        code, at = uleb(self.data, unit + 12)
        attributes = next(entry[3] for entry in self.abbreviations(unit) if entry[0] == code)
        for name, form, _ in attributes:
            if name == wanted:
                return at
            if form in UINT_FORMS:
                at += UINT_FORMS[form]
            elif form in ULEB_FORMS:
                _, at = uleb(self.data, at)
            else:
                raise AssertionError(f"form {form:#x} in the root DIE")
        raise AssertionError(f"no attribute {wanted:#x} in the root DIE")

    def break_form(self, unit):
        code, _ = uleb(self.data, unit + 12)
        root = next(entry for entry in self.abbreviations(unit) if entry[0] == code)
        positions = [form_at for name, _, form_at in root[3] if name == DW_AT_RANGES]
        assert len(positions) == 1
        self.replace(positions[0], 0x23, 0x7E, 1)

    def move_removed_function(self, old, new):
        start, end = self.sections[".debug_addr"]
        slots = [at for at in range(start + 8, end, 4) if self.u32(at) == old]
        assert len(slots) == 1, f"{len(slots)} removed functions in .debug_addr"
        self.replace(slots[0], old, new, 4)
        start, end = self.sections[".debug_line"]
        pattern = b"\x00\x05\x02" + old.to_bytes(4, "little")
        body = bytes(self.data[start:end])
        assert body.count(pattern) == 1, f"{body.count(pattern)} removed functions in .debug_line"
        self.replace(start + body.index(pattern) + 3, old, new, 4)


def main():
    folder = Path(sys.argv[1])

    def write(name, source, change):
        module = Module(folder / f"{source}.wasm")
        change(module)
        (folder / "broken" / f"{name}.wasm").write_bytes(module.data)

    def unknown_tag(module):
        entries = [entry for entry in module.abbreviations(module.units(".debug_info")[0]) if entry[1] == DW_TAG_ENUMERATOR]
        assert len(entries) == 1
        module.replace(entries[0][2], DW_TAG_ENUMERATOR, 0x7F, 1)

    def second_unit(module, section):
        units = module.units(section)
        assert len(units) == 2, section
        return units[1]

    def stop_scan(module):
        unit = second_unit(module, ".debug_info")
        module.replace(unit, module.u32(unit), 0x7FFFFFFF, 4)

    write("unsupported-form", "c-dwarf5-O0", lambda m: m.break_form(m.units(".debug_info")[0]))
    write("one-unit-unsupported", "c-dwarf5-two-units", lambda m: m.break_form(second_unit(m, ".debug_info")))
    write("line-table", "c-dwarf5-O0", lambda m: m.replace(m.units(".debug_line")[0] + 4, 5, 9, 2))
    write("one-line-table", "c-dwarf5-two-units", lambda m: m.replace(second_unit(m, ".debug_line") + 4, 5, 9, 2))
    write("scan-stopped", "c-dwarf5-two-units", stop_scan)
    write("string-index", "c-dwarf5-O0",
          lambda m: m.replace(m.root_value(m.units(".debug_info")[0], DW_AT_STR_OFFSETS_BASE), 8, 0x7FFFFFF0, 4))
    write("unknown-tag", "c-dwarf5-O0", unknown_tag)
    write("removed-at-zero", "c-dwarf5-O0", lambda m: m.move_removed_function(0xFFFFFFFF, 0))


main()
