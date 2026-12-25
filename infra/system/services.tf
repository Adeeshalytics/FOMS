data "aws_ecr_repository" "service" {
  for_each = { foms = "foms", settlement = "foms-settlement" }
  name     = each.value
}

locals {
  kafka = "${local.kafka_ip}:9092"
  tasks = {
    foms = {
      image  = "${data.aws_ecr_repository.service["foms"].repository_url}:${var.image_tag}"
      port   = 8080
      health = ["CMD-SHELL", "curl -sf http://localhost:8080/actuator/health"]
      environment = {
        FOMS_DB_URL                  = "jdbc:postgresql://${aws_db_instance.this["foms"].endpoint}/foms"
        FOMS_DB_USERNAME             = "foms"
        FOMS_KAFKA_BOOTSTRAP_SERVERS = local.kafka
      }
      secrets = { FOMS_DB_PASSWORD = "foms" }
      command = null
    }
    settlement = {
      image  = "${data.aws_ecr_repository.service["settlement"].repository_url}:${var.image_tag}"
      port   = 8081
      health = ["CMD-SHELL", "curl -sf http://localhost:8081/actuator/health"]
      environment = {
        SETTLEMENT_DB_URL            = "jdbc:postgresql://${aws_db_instance.this["settlement"].endpoint}/settlement"
        SETTLEMENT_DB_USERNAME       = "settlement"
        FOMS_KAFKA_BOOTSTRAP_SERVERS = local.kafka
      }
      secrets = { SETTLEMENT_DB_PASSWORD = "settlement" }
      command = null
    }
    # Not a service: infra/check.sh starts it once. The databases can only be reached from inside the network.
    reconcile = {
      image  = "public.ecr.aws/docker/library/postgres:16-alpine"
      port   = null
      health = null
      environment = {
        FOMS_DB_HOST       = aws_db_instance.this["foms"].address
        SETTLEMENT_DB_HOST = aws_db_instance.this["settlement"].address
      }
      secrets = { FOMS_DB_PASSWORD = "foms", SETTLEMENT_DB_PASSWORD = "settlement" }
      command = ["bash", "-c", <<-EOT
        export FOMS_PSQL="env PGPASSWORD=$FOMS_DB_PASSWORD psql -h $FOMS_DB_HOST -U foms -d foms"
        export SETTLEMENT_PSQL="env PGPASSWORD=$SETTLEMENT_DB_PASSWORD psql -h $SETTLEMENT_DB_HOST -U settlement -d settlement"
        ${file("${path.module}/../../scripts/reconcile.sh")}
      EOT
      ]
    }
  }
}

resource "aws_ecs_cluster" "main" { name = "foms" }

resource "aws_cloudwatch_log_group" "task" {
  for_each          = local.tasks
  name              = "/foms/${each.key}"
  retention_in_days = 3
}

# ECS itself uses this role to download images, write logs and read the two passwords. The applications get no AWS access.
resource "aws_iam_role" "execution" {
  name = "foms-task-execution"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "sts:AssumeRole", Principal = { Service = "ecs-tasks.amazonaws.com" } }]
  })
}

resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

resource "aws_iam_role_policy" "passwords" {
  name = "read-database-passwords"
  role = aws_iam_role.execution.id
  policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "ssm:GetParameters", Resource = [for p in aws_ssm_parameter.password : p.arn] }]
  })
}

resource "aws_ecs_task_definition" "this" {
  for_each                 = local.tasks
  family                   = "foms-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64" # about 20% cheaper than x86
  }
  container_definitions = jsonencode([merge(
    {
      name        = each.key
      image       = each.value.image
      essential   = true
      environment = [for name, value in each.value.environment : { name = name, value = value }]
      secrets     = [for name, database in each.value.secrets : { name = name, valueFrom = aws_ssm_parameter.password[database].arn }]
      logConfiguration = {
        logDriver = "awslogs"
        options   = { awslogs-group = aws_cloudwatch_log_group.task[each.key].name, awslogs-region = var.region, awslogs-stream-prefix = "task" }
      }
    },
    each.value.port == null ? {} : { portMappings = [{ containerPort = each.value.port }] },
    each.value.health == null ? {} : { healthCheck = { command = each.value.health, interval = 10, timeout = 5, retries = 3, startPeriod = 180 } },
    each.value.command == null ? {} : { command = each.value.command },
  )])
}

resource "aws_ecs_service" "this" {
  for_each                          = toset(["foms", "settlement"])
  name                              = each.key
  cluster                           = aws_ecs_cluster.main.id
  task_definition                   = aws_ecs_task_definition.this[each.key].arn
  desired_count                     = 1
  launch_type                       = "FARGATE"
  health_check_grace_period_seconds = each.key == "foms" ? 180 : null
  wait_for_steady_state             = true # apply succeeds only when the service is healthy
  depends_on                        = [aws_lb_listener.http, aws_iam_role_policy.passwords, aws_iam_role_policy_attachment.execution, aws_route_table_association.public, aws_instance.kafka]

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.this[each.key].id]
    assign_public_ip = true
  }

  dynamic "load_balancer" {
    for_each = each.key == "foms" ? [1] : []
    content {
      target_group_arn = aws_lb_target_group.foms.arn
      container_name   = "foms"
      container_port   = 8080
    }
  }

  deployment_circuit_breaker {
    enable   = true # stop after repeated failed starts instead of trying forever
    rollback = true
  }
}

resource "aws_lb" "main" {
  name               = "foms"
  load_balancer_type = "application"
  security_groups    = [aws_security_group.this["load-balancer"].id]
  subnets            = aws_subnet.public[*].id
}

resource "aws_lb_target_group" "foms" {
  name                 = "foms"
  port                 = 8080
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = aws_vpc.main.id
  deregistration_delay = 15
  health_check { path = "/actuator/health" }
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.main.arn
  port              = 80
  protocol          = "HTTP"
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.foms.arn
  }
}

output "url" { value = "http://${aws_lb.main.dns_name}" }
output "region" { value = var.region }
output "reconcile_network" {
  value = "awsvpcConfiguration={subnets=[${aws_subnet.public[0].id}],securityGroups=[${aws_security_group.this["reconcile"].id}],assignPublicIp=ENABLED}"
}
