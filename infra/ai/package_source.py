"""CI에서 검사한 소스 경로만 패키징하며 Git 실행 파일이나 실행 환경·비공개 파일은 포함하지 않는다."""
import pathlib,sys,tarfile
ROOTS=('.gitlab-ci.yml','.gitlab/ci/ai.yml','ai-lab/README.md','ai-lab/.gitignore',
       'ai-lab/requirements','ai-lab/ci','ai-lab/notice_ai','infra/ai')
EXTENSIONS={'.py','.json','.yml','.yaml','.toml','.lock','.txt','.md','.sh','.service','.in','.example','.java'}
SKIP_DIRS={'__pycache__','.venv','node_modules','runs','cache','data'}
# 배포 압축 파일의 ci_selftest에 필요한 템플릿이며 등록 토큰은 포함하지 않는다.
REQUIRED_EXAMPLES={'ai-lab/ci/fixtures/runner-config.toml.example'}

def package(root,destination,roots=ROOTS):
    root=pathlib.Path(root).resolve();destination=pathlib.Path(destination)
    files=[]
    for name in roots:
        start=root/name
        if not start.exists():raise ValueError('Missing source root: '+name)
        for p in ([start] if start.is_file() else sorted(start.rglob('*'))):
            relative=p.relative_to(root)
            if set(relative.parts)&SKIP_DIRS:continue
            if p.is_symlink():raise ValueError('Source symlink rejected')
            if not p.is_file():continue
            if p.name.endswith('.example') and relative.as_posix() not in REQUIRED_EXAMPLES:continue
            if p.name.startswith('.env') or p.suffix in {'.pem','.key','.sqlite','.safetensors','.pth'}:raise ValueError('Private/runtime file rejected')
            if p.name!='.gitignore' and p.suffix not in EXTENSIONS:raise ValueError('Unexpected source file: '+str(relative))
            files.append((relative.as_posix(),p))
    if len(files)>5000 or sum(p.stat().st_size for _,p in files)>100*1024*1024:raise ValueError('Source size limit')
    with tarfile.open(destination,'w',format=tarfile.PAX_FORMAT) as t:
        for name,p in sorted(files):
            info=t.gettarinfo(str(p),arcname=name);info.uid=info.gid=0;info.uname=info.gname='';info.mtime=0;info.mode=0o644
            with p.open('rb') as f:t.addfile(info,f)
    return len(files)

if __name__=='__main__':print('Packaged source files:',package(pathlib.Path.cwd(),sys.argv[1]))
