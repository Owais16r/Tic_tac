.PHONY: build run test clean
build: ; ./build.sh
run:   ; ./run.sh
test:  ; ./test.sh
clean: ; rm -rf out out-test dist
