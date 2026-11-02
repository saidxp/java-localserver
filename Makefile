# LocalServer — build / run / test / stress shortcuts.
# Run `make help` for the available targets.

JAVA ?= java
JAVAC ?= javac
OUT := out
UNIT_OUT := out-unit
SRC := $(shell find src -name '*.java')
UNIT_SRC := $(shell find tests/unit -name '*.java')
UNIT_CLASSES := $(shell find tests/unit -name '*Test.java' | sed 's|^tests/unit/||; s|\.java$$||; s|/|.|g' | sort)
MAIN_CLASS := httpserver.Main
CONFIG := config.json
PIDFILE := srv.pid

.PHONY: help build run run-bg stop test test-unit stress clean

help:
	@echo "make build   - compile all Java sources into $(OUT)/"
	@echo "make run     - build and run the server in the foreground"
	@echo "make run-bg  - build and start the server in the background (writes $(PIDFILE))"
	@echo "make stop    - stop the background server"
	@echo "make test    - build, run unit tests, start server, run functional tests, stop server"
	@echo "make test-unit - compile and run the Java unit tests"
	@echo "make stress  - start server, run load/availability + RSS check, stop server"
	@echo "make clean   - remove build output, logs, pidfile, and uploaded test files"

build:
	@mkdir -p $(OUT)
	$(JAVAC) -d $(OUT) $(SRC)
	@echo "compiled $(words $(SRC)) source files -> $(OUT)/"

run: build
	$(JAVA) -cp $(OUT) $(MAIN_CLASS) $(CONFIG)

run-bg: build
	@if [ -f $(PIDFILE) ] && kill -0 $$(cat $(PIDFILE)) 2>/dev/null; then \
		echo "server already running (pid $$(cat $(PIDFILE)))"; \
	else \
		$(JAVA) -cp $(OUT) $(MAIN_CLASS) $(CONFIG) > run.log 2>&1 & echo $$! > $(PIDFILE); \
		sleep 1.5; echo "server started pid=$$(cat $(PIDFILE))"; \
	fi

stop:
	@if [ -f $(PIDFILE) ]; then kill $$(cat $(PIDFILE)) 2>/dev/null; rm -f $(PIDFILE); echo "server stopped"; fi

test: build test-unit
	@$(MAKE) --no-print-directory run-bg
	@python3 tests/run_tests.py 8080 9090; code=$$?; \
	$(MAKE) --no-print-directory stop; \
	exit $$code

test-unit: build
	@mkdir -p $(UNIT_OUT)
	@if [ -z "$(UNIT_SRC)" ]; then echo "no unit tests yet"; exit 0; fi; \
	$(JAVAC) -cp $(OUT) -d $(UNIT_OUT) $(UNIT_SRC) && \
	for c in $(UNIT_CLASSES); do echo "== $$c =="; $(JAVA) -cp $(OUT):$(UNIT_OUT) $$c || exit 1; done

stress: run-bg
	@python3 tests/stress.py $$(cat $(PIDFILE)) 3000 50 8080; code=$$?; \
	$(MAKE) --no-print-directory stop; \
	exit $$code

clean:
	rm -rf $(OUT) $(UNIT_OUT) run.log $(PIDFILE)
	rm -f www/uploads/harness.txt www/uploads/mp.txt www/uploads/big.bin
	@echo "cleaned"
