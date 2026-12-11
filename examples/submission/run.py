#!/usr/bin/env python3
"""Full submit -> approve -> add -> build fixture; never writes to GitHub or Nexus."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import unquote, urlsplit
import zipfile

def fake_gh():
    """Minimal release/issue transport; a duplicate write is a test failure."""
    import hashlib
    import re
    work = Path(os.environ["FIXTURE_GH"])
    commit = (work / "commit").read_text().strip()
    state_path = work / "state.json"
    state = json.loads(state_path.read_text()) if state_path.exists() else {"release": None, "assets": [], "issues": []}
    args = sys.argv[1:]
    if args[0] == "api":
        path = unquote(args[-1])
        if path.endswith("/commits/" + commit):
            result = {"sha": commit}
        elif path.endswith("/git/matching-refs/tags/v1.0.0"):
            result = [[{"ref":"refs/tags/v1.0.0", "object":{"type":"commit","sha":commit}}]] if state["release"] else [[]]
        elif path.endswith("/git/ref/tags/v1.0.0"):
            result = {"object":{"type":"commit","sha":commit}}
        elif path.endswith("/releases"):
            result = [[state["release"]]] if state["release"] else [[]]
        elif path.endswith("/releases/tags/v1.0.0"):
            result = state["release"]
        elif path.endswith("/releases/7/assets"):
            result = [state["assets"]]
        elif path.endswith("/issues?state=all"):
            result = [state["issues"]]
        elif re.fullmatch(r"repos/[\w.-]+/[\w.-]+", path):
            result = {"visibility":"public", "full_name":path.removeprefix("repos/"), "has_issues":True}
        else:
            raise AssertionError(path)
        print(json.dumps(result))
        return
    if args[:2] == ["release", "create"]:
        assert not state["release"]
        assert args[args.index("--target")+1] == commit
        state["release"] = {"tag_name":"v1.0.0", "id":7, "draft":False}
        paths = args[args.index("--notes")+2:]
        assert len(paths) == 2
        for arg in paths:
            source = Path(arg)
            shutil.copyfile(source, work / source.name)
            state["assets"].append({"name":source.name, "digest":"sha256:" + hashlib.sha256(source.read_bytes()).hexdigest()})
        print("https://github.com/example/library/releases/tag/v1.0.0")
    elif args[:2] == ["issue", "create"]:
        assert not state["issues"]
        url = "https://github.com/example/index/issues/1"
        state["issues"].append(dict(title=args[args.index("--title")+1], body=args[args.index("--body")+1], html_url=url, state="open"))
        print(url)
    else:
        raise AssertionError(args)
    state_path.write_text(json.dumps(state))

def main():
    if len(sys.argv) < 3:
        raise SystemExit("Usage: run.py APPROVAL_SCRIPT COMPILER_COMMAND [ARGS...]")
    approval = Path(sys.argv[1]).resolve()
    compiler = sys.argv[2:]
    examples = Path(__file__).resolve().parent.parent / "libraries"
    spec = importlib.util.spec_from_file_location("approval", approval)
    reviewer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(reviewer)
    with tempfile.TemporaryDirectory(prefix="mcfpp-submit-e2e-") as path:
        work = Path(path)
        fixtures = {}
        for name in ("producer", "consumer"):
            fixtures[name] = shutil.copytree(examples / name, work / name, ignore=shutil.ignore_patterns("mcfpm.toml"))
        producer, consumer = fixtures["producer"], fixtures["consumer"]
        repo = work / "registry"
        def configure_repository(directory, registry=repo):
            with (directory / "mcfpp.toml").open("a") as config:
                config.write(f'\n[mcfpm]\ndefault-repository = "fixture"\n[mcfpm.repositories]\nfixture = "{registry.as_uri()}/"\n[mcfpm.bindings]\nfixture = "fixture"\n')
        def publish_helper(version, label):
            project = work / f"helper-{version}"
            (project / "src").mkdir(parents=True)
            (project / "mcfpp.toml").write_text(f'''schema = 1
name = "helper"
namespace = "fixture.helper"
version = "26.3"
sourcePath = "src"
args = ["-ignoreStdLib"]
[library]
coordinate = "fixture:helper"
version = "{version}"
[publish]
license = "MIT"
''')
            (project / "src/helper.mcfpp").write_text(
                f"namespace fixture.helper\nfunc helperValue():int {{\n  /say helper-{label}\n  return 2\n}}\n")
            subprocess.run([*compiler, "--project", str(project), "submit", "--dry-run"], cwd=project, check=True,
                           stdout=subprocess.DEVNULL)
            base = f"helper-{version}"
            folder = project / ".mcfpp/submission" / base
            descriptor, payload = f"{base}.mcfpkg", f"{base}-mcfpp.zip"
            desc, zipped = (folder/descriptor).read_bytes(), (folder/payload).read_bytes()
            reviewer.stage(dict(coordinate="fixture:helper", version=version, minecraft="26.3", license="MIT",
                                classifier="mcfpp", repository="example/helper", descriptor=descriptor, payload=payload,
                                descriptor_sha256=reviewer.digest(desc), payload_sha256=reviewer.digest(zipped)),
                           desc, zipped, repo)
        publish_helper("1.0.0", "one")
        config = producer / "mcfpp.toml"
        config.write_text(config.read_text().replace("noDatapack = true\n", "").replace(', "-isLib"', ''))
        configure_repository(producer)
        library = producer / "src/library.mcfpp"
        library.write_text(library.read_text().replace("namespace fixture.package", "namespace fixture.package\nimport fixture.helper:*")
                           .replace("return value+1", "return value+helperValue()"))
        subprocess.run([*compiler, "--project", str(producer), "add", "fixture:helper@^1.0.0"],
                       cwd=producer, check=True, stdout=subprocess.DEVNULL)
        with (producer / "mcfpp.toml").open("a") as file:
            file.write('\n[publish]\nlicense = "MIT"\n[publish.github]\nissue-repo = "example/index"\n')
        (producer / ".gitignore").write_text(".mcfpp/\nout/\n")
        def git(*args):
            return subprocess.check_output(["git", *args], cwd=producer, text=True).strip()
        git("init", "-q")
        git("remote", "add", "origin", "https://github.com/example/library.git")
        git("add", ".")
        git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "-c", "commit.gpgsign=false", "commit", "-qm", "Fixture")
        gh_data = work / "github"
        gh_data.mkdir()
        (gh_data / "commit").write_text(git("rev-parse", "HEAD"))
        binaries = work / "bin"
        binaries.mkdir()
        shim = binaries / "gh"
        shim.symlink_to(Path(__file__).resolve())
        env = dict(os.environ, PATH=str(binaries)+os.pathsep+os.environ["PATH"], FIXTURE_GH=str(gh_data),
                   JAVA_TOOL_OPTIONS=os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Djava.awt.headless=true")
        def cli(directory, *args):
            return subprocess.check_output([*compiler, "--project", str(directory), *args], env=env, cwd=directory, text=True)
        dry = cli(producer, "submit", "--dry-run")
        assert "Prepared fixture:semantic-lib@1.0.0" in dry and not (gh_data / "state.json").exists(), dry
        print("PASS local preparation without external writes", flush=True)
        draft = cli(producer, "submit")
        assert "template=mcfpp_library.yml" in draft and "submission=" in draft, draft
        assert not json.loads((gh_data/"state.json").read_text())["issues"]
        for _ in range(2):
            issue_result = cli(producer, "submit", "--create-issue")
            assert "https://github.com/example/index/issues/1" in issue_result
        state = json.loads((gh_data / "state.json").read_text())
        assert len(state["assets"]) == 2 and len(state["issues"]) == 1
        print("PASS release assets, fallback form, CLI issue and idempotent retry", flush=True)
        event = {"issue":state["issues"][0], "action":"labeled", "label":{"name":"approved-library"}}
        try:
            reviewer.submission(event, False)
        except ValueError:
            pass
        else:
            raise AssertionError("Non-admin approval accepted")
        data = reviewer.submission(event, True)
        def download(url, limit):
            parsed = urlsplit(url)
            assert parsed.netloc in {"github.com", "api.github.com"}
            if "/git/ref/tags/" in parsed.path:
                return json.dumps({"object":{"type":"commit","sha":(gh_data/"commit").read_text()}}).encode()
            assert "/releases/download/v1.0.0/" in parsed.path
            body = (gh_data / unquote(parsed.path.rsplit("/", 1)[1])).read_bytes()
            assert len(body) <= limit
            return body
        descriptor, payload, mni = reviewer.fetch(data, download)
        assert mni is None
        dependencies = json.loads(descriptor)["dependencies"]
        assert [(p["packageId"], p["requirement"]) for p in dependencies] == [("fixture:helper", "1.0.0")], dependencies
        assert json.loads((producer/"mcfpp-packages.json").read_text())["mcfpp"]["fixture:helper"] == "^1.0.0"
        publish_helper("1.1.0", "newer")
        assert (repo/"fixture/helper/1.1.0/helper-1.1.0.mcfpkg").is_file()
        try:
            reviewer.stage(data, descriptor, payload+b"x", repo)
        except ValueError:
            assert not (repo/"fixture/semantic-lib").exists()
        else:
            raise AssertionError("Tampered payload was accepted")
        reviewer.stage(data, descriptor, payload, repo)
        reviewer.stage(data, descriptor, payload, repo)
        print("PASS admin approval, digest enforcement and Maven staging", flush=True)
        with zipfile.ZipFile(gh_data / data["payload"]) as archive:
            assert {"bin.mclib","module.json"} <= set(archive.namelist())
        shutil.rmtree(producer)
        configure_repository(consumer)
        cli(consumer, "add", "fixture:semantic-lib@1.0.0")
        lock = (consumer / "mcfpp.lock").read_bytes()
        cli(consumer, "build", "--locked")
        assert (consumer/"mcfpp.lock").read_bytes() == lock
        bodies = "\n".join(file.read_text() for file in (consumer/"out").rglob("*.mcfunction"))
        assert "say installed-private-body" in bodies, bodies
        assert "say helper-one" in bodies and "say helper-newer" not in bodies, bodies
        print("PASS exact dependency 1.0.0 survives fresh resolution with 1.1.0 available")
        assert (consumer/"out/mcfpp/data/fixture.package/tags/function/extra.json").is_file()
        print("PASS clean consumer installed then called library; emitted private body and copied resource")

if __name__ == "__main__":
    if Path(sys.argv[0]).name == "gh":
        fake_gh()
    else:
        main()
