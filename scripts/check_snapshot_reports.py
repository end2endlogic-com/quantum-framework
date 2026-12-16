"""Check Surefire discovery before allowing either snapshot gate to pass."""
import sys
from pathlib import Path
from xml.etree import ElementTree

REQUIRED_CI = {
    "com.e2eq.framework.service.access.ApplicationAccessAuthorityTest",
    "com.e2eq.framework.service.access.ApplicationAccessRequireApplicationTest",
    "com.e2eq.framework.rest.filters.XRealmMembershipRolesTest",
    "com.e2eq.framework.util.security.TokenClaimReaderGuardTest",
}


def check(lane, root):
    names = (root / ".github/regression-tests.txt").read_text().splitlines()
    if not names or len(set(names)) != len(names) or any(
        not all(part.isidentifier() for part in name.split(".")) for name in names
    ):
        raise ValueError("Expected unique fully qualified regression class names")
    regression = set(names)
    reports = [ElementTree.parse(path).getroot()
               for path in root.glob("*/target/surefire-reports/TEST-*.xml")]
    actual = {suite.attrib["name"] for suite in reports}
    executed = {suite.attrib["name"] for suite in reports
                if int(suite.attrib["tests"]) > int(suite.attrib["skipped"])}
    if lane == "regression":
        missing, unexpected = regression - executed, actual - regression
    elif lane == "ci":
        missing, unexpected = REQUIRED_CI - executed, actual & regression
    else:
        raise ValueError(f"Unknown test category {lane}")
    if missing or unexpected:
        raise ValueError(f"{lane}: missing or skipped {sorted(missing)}, unexpected {sorted(unexpected)}")
    print(f"{lane}: {len(reports)} suites, {sum(int(s.attrib['tests']) for s in reports)} cases")


if __name__ == "__main__":
    check(sys.argv[1], Path(__file__).resolve().parents[1])
